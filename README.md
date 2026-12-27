# Yandex Music Remote

Пульт управления официальным приложением **Яндекс.Музыка** на Windows с Android-телефона — в стиле Spotify Connect.  
**Без Vercel, без серверов, без подписок.**

[![Latest Release](https://img.shields.io/github/v/release/Suetzume/yandex-music-remote?include_prereleases&label=Release)](https://github.com/Suetzume/yandex-music-remote/releases)
[![Android APK](https://img.shields.io/badge/Android-APK%208.0+-FFCC00?logo=android&logoColor=white)](https://github.com/Suetzume/yandex-music-remote/releases/latest)
[![Windows](https://img.shields.io/badge/Windows-10%20%2F%2011-0078D6?logo=windows&logoColor=white)](https://github.com/Suetzume/yandex-music-remote/releases/latest)

**Текущая версия:** `бета 1.1`

---

## Скачать готовые файлы

Перейдите в раздел **[Releases](https://github.com/Suetzume/yandex-music-remote/releases/latest)** и скачайте:
- **`YandexMusicRemote-beta-1.1.apk`** — приложение для Android (постоянная подпись: все будущие обновления ставятся поверх без удаления!).
- **`pc-agent-beta-1.1.zip`** — агент для ПК на Windows (работает без `npm install`).

---

## Быстрый старт (за 1 минуту)

### 1. На ПК (Windows)
1. Распакуй `pc-agent-beta-0.5.zip` (или открой папку `pc-agent/` из репозитория).
2. Убедись, что установлен **Node.js**.
3. Запусти **`start.bat`** — в консоли появятся твои адреса:
   - `http://localhost:3847` — проверка прямо на ПК;
   - `http://192.168.x.x:3847` — адрес по домашнему Wi-Fi;
   - `http://100.x.x.x:3847` — адрес через Tailscale (если установлен).
4. Открой официальное приложение **Яндекс.Музыка** и включи любой трек.

> Если телефон не видит ПК по Wi-Fi, один раз разреши порт `3847` в брандмауэре Windows.

### 2. На телефоне (Android)
1. Установи **`YandexMusicRemote-beta-0.5.apk`** (при необходимости разреши установку из неизвестных источников).
2. В приложении нажми **⚙** и проверь:
   - **Wi-Fi (LAN) адрес** (например, `http://192.168.0.16:3847`);
   - **Tailscale адрес** (опционально — для управления вне дома через мобильный интернет);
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
│   ├── start.bat             # Запуск в один клик
│   └── public/index.html     # Встроенный веб-пульт для быстрой локальной проверки
├── android-app/              # Нативное Android-приложение (Kotlin + Material 3)
├── .github/workflows/        # Автосборка APK и публикация в Releases
├── PLAN.md                   # Архитектура и дорожная карта
└── BETA_LOG.md               # Подробный журнал всех изменений (бета 0.1, 0.2, ...)
```

## Документация
- [PLAN.md](PLAN.md) — план разработки и архитектура.
- [BETA_LOG.md](BETA_LOG.md) — журнал изменений по версиям.
