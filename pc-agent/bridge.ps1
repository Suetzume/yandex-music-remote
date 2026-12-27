# Persistent Windows SMTC + CoreAudio Volume Bridge
# Communicates via line-delimited JSON on stdin/stdout for low latency.

$ErrorActionPreference = 'Stop'
[Console]::InputEncoding = [System.Text.Encoding]::UTF8
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -AssemblyName System.Runtime.WindowsRuntime

# Built-in Windows MCI MP3 Player (winmm.dll) — zero deps, no dispatcher loop needed, exact position/seek!
$mciCode = @'
using System;
using System.Runtime.InteropServices;
using System.Text;

namespace YandexRemoteMci {
    public static class Mp3Player {
        [DllImport("winmm.dll", CharSet = CharSet.Unicode)]
        private static extern int mciSendString(string command, StringBuilder buffer, int bufferSize, IntPtr hwndCallback);

        private const string Alias = "ymtrack";

        private static string Cmd(string command) {
            var sb = new StringBuilder(256);
            mciSendString(command, sb, sb.Capacity, IntPtr.Zero);
            return sb.ToString().Trim();
        }

        public static void OpenAndPlay(string path) {
            Cmd("close " + Alias);
            Cmd("open \"" + path + "\" type mpegvideo alias " + Alias);
            Cmd("set " + Alias + " time format milliseconds");
            Cmd("play " + Alias);
        }

        public static void Play() {
            var mode = GetMode();
            if (mode == "paused") {
                Cmd("resume " + Alias);
            } else {
                Cmd("play " + Alias);
            }
        }

        public static void Pause() {
            Cmd("pause " + Alias);
        }

        public static void Stop() {
            Cmd("stop " + Alias);
            Cmd("close " + Alias);
        }

        public static void SeekMs(long ms) {
            if (ms < 0) ms = 0;
            bool wasPlaying = (GetMode() == "playing");
            Cmd("seek " + Alias + " to " + ms);
            if (wasPlaying) Cmd("play " + Alias);
        }

        public static long GetPositionMs() {
            long val;
            return long.TryParse(Cmd("status " + Alias + " position"), out val) ? val : 0;
        }

        public static long GetLengthMs() {
            long val;
            return long.TryParse(Cmd("status " + Alias + " length"), out val) ? val : 0;
        }

        public static string GetMode() {
            return Cmd("status " + Alias + " mode").ToLowerInvariant();
        }
    }
}
'@
Add-Type -TypeDefinition $mciCode -Language CSharp

$script:localMode = $false
$script:localPlaying = $false
$script:localTitle = ""
$script:localArtist = ""
$script:localAlbum = ""
$script:localTrackId = ""
$script:localDurationMs = 0
$script:localEnded = $false

# WinRT async helper
$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
})[0]

function Await-WinRT($WinRtTask, $ResultType) {
    $asTask = $asTaskGeneric.MakeGenericMethod($ResultType)
    $netTask = $asTask.Invoke($null, @($WinRtTask))
    $netTask.Wait(-1) | Out-Null
    $netTask.Result
}

# Preload WinRT Media types
$null = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType=WindowsRuntime]
$null = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties, Windows.Media.Control, ContentType=WindowsRuntime]
$null = [Windows.Storage.Streams.IRandomAccessStreamWithContentType, Windows.Storage.Streams, ContentType=WindowsRuntime]
$null = [Windows.Storage.Streams.IInputStream, Windows.Storage.Streams, ContentType=WindowsRuntime]
$null = [Windows.Storage.Streams.DataReader, Windows.Storage.Streams, ContentType=WindowsRuntime]
$asStreamForRead = [System.IO.WindowsRuntimeStreamExtensions].GetMethod('AsStreamForRead', [type[]]@([Windows.Storage.Streams.IInputStream]))

# CoreAudio Volume Helper (Windows Vista+)
$audioCode = @'
using System;
using System.Runtime.InteropServices;

namespace YandexRemoteAudio {
    [ComImport]
    [Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface IMMDeviceEnumerator {
        int EnumAudioEndpoints(int dataFlow, int dwStateMask, out IntPtr ppDevices);
        int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice ppEndpoint);
    }

    [ComImport]
    [Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface IMMDevice {
        int Activate([MarshalAs(UnmanagedType.LPStruct)] Guid iid, int dwClsCtx, IntPtr pActivationParams, [MarshalAs(UnmanagedType.IUnknown)] out object ppInterface);
    }

    [ComImport]
    [Guid("5CDF2C82-841E-4546-9722-0CF74078229A"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface IAudioEndpointVolume {
        int RegisterControlChangeNotify(IntPtr pNotify);
        int UnregisterControlChangeNotify(IntPtr pNotify);
        int GetChannelCount(out uint pnChannelCount);
        int SetMasterVolumeLevel(float fLevelDB, Guid pguidEventContext);
        int SetMasterVolumeLevelScalar(float fLevel, Guid pguidEventContext);
        int GetMasterVolumeLevel(out float pfLevelDB);
        int GetMasterVolumeLevelScalar(out float pfLevel);
        int SetChannelVolumeLevel(uint nChannel, float fLevelDB, Guid pguidEventContext);
        int SetChannelVolumeLevelScalar(uint nChannel, float fLevel, Guid pguidEventContext);
        int GetChannelVolumeLevel(uint nChannel, out float pfLevelDB);
        int GetChannelVolumeLevelScalar(uint nChannel, out float pfLevel);
        int SetMute([MarshalAs(UnmanagedType.Bool)] bool bMute, Guid pguidEventContext);
        int GetMute([MarshalAs(UnmanagedType.Bool)] out bool pbMute);
    }

    [ComImport]
    [Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")]
    internal class MMDeviceEnumerator {}

    public static class MasterVolume {
        private static IAudioEndpointVolume GetEndpoint() {
            var enumerator = (IMMDeviceEnumerator)(new MMDeviceEnumerator());
            IMMDevice device;
            Marshal.ThrowExceptionForHR(enumerator.GetDefaultAudioEndpoint(0, 1, out device));
            object obj;
            Guid iid = typeof(IAudioEndpointVolume).GUID;
            Marshal.ThrowExceptionForHR(device.Activate(iid, 23, IntPtr.Zero, out obj));
            return (IAudioEndpointVolume)obj;
        }

        public static int GetPercent() {
            var ep = GetEndpoint();
            float level;
            Marshal.ThrowExceptionForHR(ep.GetMasterVolumeLevelScalar(out level));
            return (int)Math.Round(level * 100.0);
        }

        public static void SetPercent(int percent) {
            if (percent < 0) percent = 0;
            if (percent > 100) percent = 100;
            var ep = GetEndpoint();
            Marshal.ThrowExceptionForHR(ep.SetMasterVolumeLevelScalar(percent / 100.0f, Guid.Empty));
        }

        public static bool GetMute() {
            var ep = GetEndpoint();
            bool mute;
            Marshal.ThrowExceptionForHR(ep.GetMute(out mute));
            return mute;
        }

        public static bool ToggleMute() {
            var ep = GetEndpoint();
            bool mute;
            Marshal.ThrowExceptionForHR(ep.GetMute(out mute));
            Marshal.ThrowExceptionForHR(ep.SetMute(!mute, Guid.Empty));
            return !mute;
        }
    }
}
'@

Add-Type -TypeDefinition $audioCode -Language CSharp

# Global hardware media key fallback (VK_MEDIA_PLAY_PAUSE = 0xB3, NEXT = 0xB0, PREV = 0xB1)
$mediaKeyCode = @'
using System;
using System.Runtime.InteropServices;

namespace YandexRemoteMediaKeys {
    public static class MediaKeys {
        [DllImport("user32.dll")]
        private static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);

        private const uint KEYEVENTF_KEYUP = 0x0002;

        public static void Press(byte vk) {
            keybd_event(vk, 0, 0, UIntPtr.Zero);
            keybd_event(vk, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
        }
    }
}
'@
Add-Type -TypeDefinition $mediaKeyCode -Language CSharp

$manager = Await-WinRT ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]::RequestAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager])

$lastThumbKey = ""
$lastThumbDataUrl = ""

function Get-TargetSession {
    $sessions = $manager.GetSessions()
    if ($null -eq $sessions -or $sessions.Count -eq 0) {
        return $null
    }

    # Prefer official Yandex Music desktop app or Yandex Music web/mod session
    foreach ($s in $sessions) {
        $id = $s.SourceAppUserModelId
        if ($id -and ($id -match 'Yandex.*Music' -or $id -match 'yandex\.music' -or $id -match 'ru\.yandex\.music')) {
            return $s
        }
    }

    # Fallback: current active media session
    $current = $manager.GetCurrentSession()
    if ($null -ne $current) {
        return $current
    }
    return $sessions[0]
}

function Read-ThumbnailDataUrl($thumbRef) {
    if ($null -eq $thumbRef) { return "" }
    try {
        $winrtStream = Await-WinRT ($thumbRef.OpenReadAsync()) ([Windows.Storage.Streams.IRandomAccessStreamWithContentType])
        $netStream = $script:asStreamForRead.Invoke($null, @($winrtStream))
        $ms = New-Object System.IO.MemoryStream
        $netStream.CopyTo($ms)
        $bytes = $ms.ToArray()
        $ms.Dispose()
        $netStream.Dispose()
        if ($bytes.Length -eq 0 -or $bytes.Length -gt 5242880) {
            return ""
        }
        $contentType = "image/jpeg"
        if ($bytes.Length -ge 4 -and $bytes[0] -eq 0x89 -and $bytes[1] -eq 0x50) {
            $contentType = "image/png"
        } elseif ($bytes.Length -ge 12 -and $bytes[8] -eq 0x57 -and $bytes[9] -eq 0x45 -and $bytes[10] -eq 0x42 -and $bytes[11] -eq 0x50) {
            $contentType = "image/webp"
        }
        $b64 = [Convert]::ToBase64String($bytes)
        return "data:$contentType;base64,$b64"
    } catch {
        return ""
    }
}

function Get-PlayerState([bool]$includeThumb) {
    $vol = 0
    $muted = $false
    try {
        $vol = [YandexRemoteAudio.MasterVolume]::GetPercent()
        $muted = [YandexRemoteAudio.MasterVolume]::GetMute()
    } catch {}

    $session = Get-TargetSession

    # If user started playing directly in the official Yandex Music desktop app, switch back from localMode automatically
    if ($script:localMode -and $session) {
        $smtcInfo = $session.GetPlaybackInfo()
        if ($smtcInfo -and $smtcInfo.PlaybackStatus.ToString() -eq "Playing" -and -not $script:localPlaying) {
            $script:localMode = $false
        }
    }

    if ($script:localMode) {
        $posMs = 0
        $durMs = [int64]$script:localDurationMs
        try {
            $posMs = [YandexRemoteMci.Mp3Player]::GetPositionMs()
            $mciLen = [YandexRemoteMci.Mp3Player]::GetLengthMs()
            if ($mciLen -gt 0) { $durMs = $mciLen }
            $mciMode = [YandexRemoteMci.Mp3Player]::GetMode()
            if ($mciMode -eq "playing") {
                $script:localPlaying = $true
                $script:localEnded = $false
            } elseif ($mciMode -eq "paused") {
                $script:localPlaying = $false
            } elseif ($mciMode -eq "stopped" -and $durMs -gt 0 -and $posMs -ge ($durMs - 1000)) {
                $script:localPlaying = $false
                $script:localEnded = $true
            }
        } catch {}
        if ($posMs -lt 0) { $posMs = 0 }
        if ($durMs -gt 0 -and $posMs -gt $durMs) { $posMs = $durMs }

        return @{
            found = $true
            isYandex = $true
            localEngine = $true
            ended = $script:localEnded
            appId = "yandex-music-remote-engine"
            trackId = $script:localTrackId
            title = $script:localTitle
            artist = $script:localArtist
            album = $script:localAlbum
            status = if ($script:localPlaying) { "Playing" } else { "Paused" }
            positionMs = $posMs
            durationMs = $durMs
            thumbKey = "local|$($script:localTrackId)|$($script:localTitle)|$($script:localArtist)"
            thumbnail = ""
            volume = $vol
            muted = $muted
        }
    }

    if ($null -eq $session) {
        return @{
            found = $false
            isYandex = $false
            appId = ""
            title = ""
            artist = ""
            album = ""
            status = "Stopped"
            positionMs = 0
            durationMs = 0
            thumbnail = ""
            volume = $vol
            muted = $muted
        }
    }

    $appId = [string]$session.SourceAppUserModelId
    $isYandex = ($appId -match 'yandex' -and $appId -match 'music') -or ($appId -match 'ru\.yandex\.music')

    $info = $session.GetPlaybackInfo()
    $status = if ($info) { $info.PlaybackStatus.ToString() } else { "Unknown" }

    $timeline = $session.GetTimelineProperties()
    $posMs = if ($timeline) { [int64]$timeline.Position.TotalMilliseconds } else { 0 }
    $durMs = if ($timeline) { [int64]($timeline.EndTime.TotalMilliseconds - $timeline.StartTime.TotalMilliseconds) } else { 0 }
    if ($durMs -lt 0) { $durMs = 0 }

    # Yandex Music SMTC only updates Position on start/pause/seek, so advance it by elapsed time while Playing
    if ($timeline -and $status -eq "Playing" -and $timeline.LastUpdatedTime.Year -gt 2000) {
        $elapsedMs = [int64]([DateTimeOffset]::UtcNow - $timeline.LastUpdatedTime).TotalMilliseconds
        if ($elapsedMs -gt 0) {
            $posMs += $elapsedMs
        }
    }
    if ($posMs -lt 0) { $posMs = 0 }
    if ($durMs -gt 0 -and $posMs -gt $durMs) { $posMs = $durMs }

    $title = ""
    $artist = ""
    $album = ""
    $thumbUrl = ""
    try {
        $props = Await-WinRT ($session.TryGetMediaPropertiesAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties])
        $title = [string]$props.Title
        $artist = [string]$props.Artist
        $album = [string]$props.AlbumTitle

        $thumbKey = "$appId|$title|$artist|$album"
        if ($includeThumb) {
            if ($thumbKey -ne $script:lastThumbKey) {
                $script:lastThumbKey = $thumbKey
                $script:lastThumbDataUrl = Read-ThumbnailDataUrl $props.Thumbnail
            }
            $thumbUrl = $script:lastThumbDataUrl
        }
    } catch {}

    return @{
        found = $true
        isYandex = $isYandex
        appId = $appId
        title = $title
        artist = $artist
        album = $album
        status = $status
        positionMs = $posMs
        durationMs = $durMs
        thumbKey = "$appId|$title|$artist|$album"
        thumbnail = $thumbUrl
        volume = $vol
        muted = $muted
    }
}

# Signal ready
Write-Output '{"ready":true}'
[Console]::Out.Flush()

while ($null -ne ($line = [Console]::In.ReadLine())) {
    if ([string]::IsNullOrWhiteSpace($line)) { continue }
    try {
        $cmd = $line | ConvertFrom-Json
        $action = [string]$cmd.action
        $id = $cmd.id

        $ok = $true
        $err = $null

        switch ($action) {
            "state" {
                $incThumb = ($cmd.includeThumb -eq $true)
                $state = Get-PlayerState $incThumb
                $resp = @{ id = $id; ok = $true; state = $state }
                Write-Output ($resp | ConvertTo-Json -Compress -Depth 4)
                [Console]::Out.Flush()
                continue
            }
            "playfile" {
                # Pause official Yandex Music SMTC session so two tracks never overlap
                $s = Get-TargetSession
                if ($s) {
                    try {
                        $smtcInfo = $s.GetPlaybackInfo()
                        if ($smtcInfo -and $smtcInfo.PlaybackStatus.ToString() -eq "Playing") {
                            $null = Await-WinRT ($s.TryPauseAsync()) ([bool])
                        }
                    } catch {}
                }
                $filePath = [string]$cmd.path
                [YandexRemoteMci.Mp3Player]::OpenAndPlay($filePath)
                $script:localMode = $true
                $script:localPlaying = $true
                $script:localEnded = $false
                $script:localTitle = [string]$cmd.title
                $script:localArtist = [string]$cmd.artist
                $script:localAlbum = [string]$cmd.album
                $script:localTrackId = [string]$cmd.trackId
                $script:localDurationMs = [int64]$cmd.durationMs
                $ok = $true
            }
            "toggle" {
                if ($script:localMode) {
                    if ($script:localPlaying) {
                        [YandexRemoteMci.Mp3Player]::Pause()
                        $script:localPlaying = $false
                    } else {
                        [YandexRemoteMci.Mp3Player]::Play()
                        $script:localPlaying = $true
                        $script:localEnded = $false
                    }
                    $ok = $true
                } else {
                    $s = Get-TargetSession
                    if ($s) {
                        $ok = Await-WinRT ($s.TryTogglePlayPauseAsync()) ([bool])
                        if (-not $ok) {
                            [YandexRemoteMediaKeys.MediaKeys]::Press(0xB3)
                            $ok = $true
                        }
                    } else {
                        [YandexRemoteMediaKeys.MediaKeys]::Press(0xB3)
                        $ok = $true
                    }
                }
            }
            "play" {
                if ($script:localMode) {
                    [YandexRemoteMci.Mp3Player]::Play()
                    $script:localPlaying = $true
                    $script:localEnded = $false
                    $ok = $true
                } else {
                    $s = Get-TargetSession
                    if ($s) {
                        $ok = Await-WinRT ($s.TryPlayAsync()) ([bool])
                        if (-not $ok) {
                            [YandexRemoteMediaKeys.MediaKeys]::Press(0xB3)
                            $ok = $true
                        }
                    } else {
                        [YandexRemoteMediaKeys.MediaKeys]::Press(0xB3)
                        $ok = $true
                    }
                }
            }
            "pause" {
                if ($script:localMode) {
                    [YandexRemoteMci.Mp3Player]::Pause()
                    $script:localPlaying = $false
                    $ok = $true
                } else {
                    $s = Get-TargetSession
                    if ($s) {
                        $ok = Await-WinRT ($s.TryPauseAsync()) ([bool])
                        if (-not $ok) {
                            [YandexRemoteMediaKeys.MediaKeys]::Press(0xB3)
                            $ok = $true
                        }
                    } else {
                        $ok = $false
                        $err = "No media session"
                    }
                }
            }
            "next" {
                $s = Get-TargetSession
                if ($s) {
                    $ok = Await-WinRT ($s.TrySkipNextAsync()) ([bool])
                    if (-not $ok) {
                        [YandexRemoteMediaKeys.MediaKeys]::Press(0xB0)
                        $ok = $true
                    }
                } else {
                    [YandexRemoteMediaKeys.MediaKeys]::Press(0xB0)
                    $ok = $true
                }
            }
            "prev" {
                $s = Get-TargetSession
                if ($s) {
                    $ok = Await-WinRT ($s.TrySkipPreviousAsync()) ([bool])
                    if (-not $ok) {
                        [YandexRemoteMediaKeys.MediaKeys]::Press(0xB1)
                        $ok = $true
                    }
                } else {
                    [YandexRemoteMediaKeys.MediaKeys]::Press(0xB1)
                    $ok = $true
                }
            }
            "seek" {
                if ($script:localMode) {
                    $posMs = [int64]$cmd.value
                    [YandexRemoteMci.Mp3Player]::SeekMs($posMs)
                    $ok = $true
                } else {
                    $s = Get-TargetSession
                    if ($s) {
                        $posMs = [int64]$cmd.value
                        if ($posMs -lt 0) { $posMs = 0 }
                        $ticks = $posMs * 10000L
                        $ok = Await-WinRT ($s.TryChangePlaybackPositionAsync($ticks)) ([bool])
                    } else {
                        $ok = $false
                        $err = "No media session"
                    }
                }
            }
            "volume" {
                $val = [int]$cmd.value
                [YandexRemoteAudio.MasterVolume]::SetPercent($val)
            }
            "mute" {
                $null = [YandexRemoteAudio.MasterVolume]::ToggleMute()
            }
            default {
                $ok = $false
                $err = "Unknown action: $action"
            }
        }

        if ($action -in @("toggle", "play", "pause", "next", "prev", "seek")) {
            Start-Sleep -Milliseconds 120
        }
        $state = Get-PlayerState $false
        $resp = @{ id = $id; ok = $ok; error = $err; state = $state }
        Write-Output ($resp | ConvertTo-Json -Compress -Depth 4)
        [Console]::Out.Flush()
    } catch {
        $resp = @{ id = $null; ok = $false; error = $_.Exception.Message }
        Write-Output ($resp | ConvertTo-Json -Compress)
        [Console]::Out.Flush()
    }
}
