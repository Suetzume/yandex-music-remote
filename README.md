# Yandex Music Remote

Пульт управления официальным приложением **Яндекс.Музыка** на Windows с Android-телефона — в стиле Spotify Connect.  
**Без Vercel, без серверов, без подписок.**

[![Latest Release](https://img.shields.io/github/v/release/Suetzume/yandex-music-remote?include_prereleases&label=Release)](https://github.com/Suetzume/yandex-music-remote/releases)
[![Android APK](https://img.shields.io/badge/Android-APK%208.0+-FFCC00?logo=android&logoColor=white)](https://github.com/Suetzume/yandex-music-remote/releases/latest)
[![Windows](https://img.shields.io/badge/Windows-10%20%2F%2011-0078D6?logo=windows&logoColor=white)](https://github.com/Suetzume/yandex-music-remote/releases/latest)

**Текущая версия:** `бета 1.6`

---

## Как это работает (архитектура)

```mermaid
flowchart LR
    A["Android App\n(Kotlin + Material 3)"] -->|"Wi-Fi (LAN)\nHTTP + SSE"| S["PC-Agent (server.js)\nпорт 3847 + PIN"]
    A -->|"SIM-интернет\n(Cloudflare Tunnel / Tailscale)"| S
    W["Web Remote\n(pc-agent/public/index.html)"] -->|"HTTP + SSE"| S

    S -->|"Системные медиа-кнопки\nи громкость"| PS["bridge.ps1\n(Windows SMTC / CoreAudio)"]
    S -->|"Поиск, волна,\n320 kbps MP3 + MCI"| YM["yandex.js"]
    S -->|"Удалённый запуск\nтреков Connect"| YN["ynison.js\n(протокол Ynison)"]
```

### Поток управления треком и обновления состояния

```mermaid
sequenceDiagram
    actor User as Пользователь (телефон)
    participant App as Android / Web Remote
    participant Agent as PC-Agent (server.js)
    participant Engine as SMTC / Ynison / MP3-MCI

    App->>Agent: Подписка SSE /events (PIN, если включён)
    Agent-->>App: Текущий трек, позиция, громкость, режим
    User->>App: Play / Pause / Next / Поиск трека
    App->>Agent: POST /command (Play/Next/Seek/PlayTrack)
    Agent->>Engine: Выполнение команды на Windows
    Engine-->>Agent: Новое состояние плеера
    Agent-->>App: Push-обновление через SSE
```

---

## Скриншоты приложения (Android)

> Живые скриншоты с подключённым PC-агентом (`бета 1.6`). Личный аккаунт на экране настроек скрыт.

| Главная («Моя волна» и плеер) | Настройки Яндекс.Музыки | Подключение к ПК |
| :---: | :---: | :---: |
| <img src="docs/screenshots/android-home.jpg" width="240" alt="Главная"> | <img src="docs/screenshots/android-settings.jpg" width="240" alt="Настройки"> | <img src="docs/screenshots/android-connecting.jpg" width="240" alt="Подключение"> |

---

## Скачать готовые файлы

Перейдите в раздел **[Releases](https://github.com/Suetzume/yandex-music-remote/releases/latest)** и скачайте:
- **`YandexMusicRemote-beta-1.6.apk`** — приложение для Android (ставится поверх `1.1+` без удаления!).
- **`pc-agent-beta-1.6.zip`** — агент для ПК на Windows (работает в фоне без открытых окон `cmd`).

---

## Быстрый старт (за 1 минуту)

### 1. На ПК (Windows)
1. Распакуй **`pc-agent-beta-1.6.zip`** (или открой папку `pc-agent/` из репозитория).
2. Убедись, что установлен **Node.js**.
3. Запусти **`start.bat`** (или **`start-hidden.vbs`** для работы в фоне без окна `cmd`) — в консоли появятся адреса:
   - `http://localhost:3847` — проверка прямо на ПК;
   - `http://192.168.x.x:3847` — адрес по домашнему Wi-Fi;
   - `http://100.x.x.x:3847` — адрес через Tailscale (если установлен).
4. Открой официальное приложение **Яндекс.Музыка** и включи любой трек.

> Если телефон не видит ПК по Wi-Fi, один раз запусти `allow-firewall.bat` (откроет порт `3847` в брандмауэре Windows).

### 2. На телефоне (Android)
1. Установи **`YandexMusicRemote-beta-1.6.apk`** (при необходимости разреши установку из неизвестных источников).
2. В приложении нажми **⚙** и проверь:
   - **Wi-Fi (LAN) адрес** (например, `http://192.168.0.16:3847`);
   - **Tailscale / Cloudflare адрес** (опционально — для управления вне дома через мобильный интернет);
   - **PIN-код** (если включён в `pc-agent/config.json`).

### 3. Быстрая проверка без пересборки APK
Просто открой в браузере телефона или ПК адрес `http://<IP_ПК>:3847` — ПК-агент отдаёт встроенный мобильный пульт.

---

## Как управлять по SIM-интернету (вне дома, без Vercel)

### Вариант 1: Без VPN на телефоне (Cloudflare Tunnel) — проще всего
1. Запусти **`pc-agent/start-internet.bat`** на ПК (при первом запуске сам скачает официальный `cloudflared.exe`).
2. Скопируй из консоли HTTPS-ссылку вида `https://xxxxx.trycloudflare.com`.
3. В приложении на телефоне нажми **⚙** → вставь её в поле **SIM-интернет (Cloudflare HTTPS или Tailscale)**.
4. Приложение само работает по Wi-Fi дома, а через мобильную сеть (LTE/5G) переключается на этот туннель!

> Для безопасности при использовании интернета рекомендуем включить PIN-код в `pc-agent/config.json` (`"pinEnabled": true`).

### Вариант 2: Постоянный IP (Tailscale)
1. Поставь бесплатный **[Tailscale](https://tailscale.com/)** на ПК и на телефон (один аккаунт).
2. Скопируй `100.x.x.x` IP твоего ПК из Tailscale.
3. Вставь `http://100.x.x.x:3847` в то же поле в настройках приложения (⚙).

---

## Структура репозитория

```text
yandex-music-remote/
├── pc-agent/                 # Агент для Windows (Node.js + PowerShell SMTC/CoreAudio)
│   ├── server.js             # HTTP + SSE сервер (порт 3847) и защита по PIN
│   ├── bridge.ps1            # Мост к Windows SMTC и системной громкости
│   ├── yandex.js             # Поиск, «Моя волна», 320 kbps MP3 + Windows MCI движок
│   ├── ynison.js             # Протокол Ynison (Yandex Music Connect)
│   ├── start.bat             # Запуск с консолью
│   ├── start-hidden.vbs      # Запуск в фоне без окна cmd
│   ├── start-internet.bat    # Cloudflare Tunnel для доступа по SIM-интернету
│   └── public/index.html     # Встроенный мобильный веб-пульт
├── android-app/              # Нативное Android-приложение (Kotlin + Material 3)
├── docs/screenshots/         # Скриншоты интерфейса для README
├── .github/workflows/        # Автосборка APK и публикация в Releases
├── PLAN.md                   # Архитектура и дорожная карта
└── BETA_LOG.md               # Подробный журнал всех изменений (бета 0.1 – 1.6)
```

## Документация
- [PLAN.md](PLAN.md) — план разработки и архитектура.
- [BETA_LOG.md](BETA_LOG.md) — журнал изменений по версиям.
