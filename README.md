# deepseek-chat (unofficial multi-device build)

English | [简体中文](README.zh-CN.md)

DeepSeek Chat is a client for chatting through the DeepSeek API. It runs in a browser as a static frontend, or as an Android app. This repository also adds a local web service, multi-device sync on your own computer or LAN, and a phone-as-host mode for Android.

## Official upstream and this repository

This is **not an official DeepSeek repository**. It is a personally maintained, unofficial variant of the open-source [deepseek-ai/chat-demo](https://github.com/deepseek-ai/chat-demo) project (MIT). The links below go to the official upstream project:

- [Official online demo](https://deepseek-ai.github.io/chat-demo/)
- [Official upstream Releases](https://github.com/deepseek-ai/deepseek-chat-demo/releases)

Those pages are built and published by upstream. They do not include this repository's sync service, local web service, phone host, or APK build chain. This repository currently has no hosted demo and no prebuilt Release; build it locally with the instructions below.

The upstream README lists multiple conversations, streaming answers, deep thinking, search and link reading, attachments, voice input and read-aloud, Markdown/KaTeX/Mermaid, languages and themes, and history import/export as official upstream capabilities. This build starts from that chat frontend but has its own feature set and changes: voice input and read-aloud are removed, while multi-device sync, the local web service, the phone host and APK packaging are maintained here, not upstream. The [feature list](#what-you-can-do) below describes this build.

## Quick start (browser)

Requires Node.js 22.12+ and pnpm. From a terminal:

```sh
git clone https://github.com/liuyun847/deepseek-chat.git
cd deepseek-chat
pnpm install
pnpm dev
```

Open <http://localhost:8090>. If no API key is built in, enter one in Settings before the first chat.

To produce a static site:

```sh
pnpm build
```

The output is written to `dist/`. Deploy that directory to a static web server, or open `dist/index.html` directly. Opening the file directly requires the browser to allow storage on `file://` pages and the API service to allow those cross-origin requests. To keep the API key on a local server instead of in the browser, use the [local web service](#local-web-service).

## What you can do

- **Chat:** keep multiple conversations with automatic titles, rename or delete them, edit a message, regenerate an answer, and switch between answer versions (message branches).
- **Streaming and deep thinking:** answers stream as they arrive and can be stopped. Eligible answers can be continued. Deep thinking offers Low, High and Max reasoning effort. The model and effort pickers on the input bar change the same settings as Settings → General; the model list comes from the configured API service.
- **Reading without interruptions:** when an answer finishes, the page does not jump to the bottom, and the text being read stays in place even if the thinking block above folds up. If the view has been scrolled away from the bottom, a **Jump to latest** button appears above the input; one click returns to the bottom and resumes following new text.
- **Search and link reading:** when supported by the selected model and API service, replies can use smart search, read links and show citations. Models that reject DeepSeek's extensions fall back to standard search and, when the local web service is available, its page reader. A model that supports neither search path shows the search toggle disabled. Automatic titles and date reminders also have local fallbacks when the service does not supply them. Accepted attachment formats are determined by the API service.
- **Refusals:** if the service marks an answer as refused (`stop_reason: refusal`), thinking and text already streamed remain visible, with a dismissible warning above the input. Settings → General → **Retry refused answers with third-party search** is off by default. When enabled, each retry uses one Tavily search credit, failures are silent, and the retry appears as another answer version under the same question.
- **Attachments and formatting:** upload, paste or drag in files. Render Markdown, syntax-highlighted code, KaTeX math and Mermaid diagrams.
- **Personalisation:** Simplified Chinese and English, light and dark themes, mobile layouts, location settings, named system prompts (searchable by name or content; a newly selected prompt affects later requests only), and history import/export.

## Data and storage

The API key, settings and system prompt library live in the browser's `localStorage`. Conversations and original attachments live in IndexedDB. Local data is isolated by browser profile and site origin. Messages, uploaded attachments and other request content are sent to the configured API service.

History import and export use ZIP archives; see [history import/export](src/services/chat/history/README.md) (Chinese) for details. After confirmation and successful validation, importing replaces all local conversations and attachments. An export contains conversations and original images available locally, but excludes API keys, settings and original non-image attachments.

Settings → Data → **Delete all chats** clears all local conversations, original attachments and unsent drafts after confirmation, stops ongoing replies, and returns to a new chat. The API key and settings are kept. Files already uploaded to the API service are not deleted.

## Multi-device sync

`sync-server/` is a small, zero-dependency Node service for sharing chats between devices you trust, over this computer or your LAN. It is not a hosted cloud service.

### What syncs

- **Synced:** chats and messages (including branches), the device-independent settings, and each system prompt plus the currently selected prompt.
- **Never synced:** the API key, device ID and device name. Attachment files are also not synced: only their name, size and type travel between devices.
- **Changes:** records unique to either device are kept. If both devices change the same record, the most recent edit wins. Settings are one whole record, so the newest copy replaces the old one. Deletions carry a deletion marker, so a deleted chat is not pulled back from another device.

The [sync-server reference](sync-server/README.md) documents the five record kinds, the API, merge rules and protocol version 2.

### Start the sync service (Windows)

From the repository root:

```powershell
node sync-server\gen-cert.mjs   # first run: create a self-signed HTTPS certificate
.\sync-server\start.ps1         # start in a hidden window on https://127.0.0.1:7788
.\sync-server\stop.ps1          # stop the service
```

The service needs Node.js 22+ and uses built-in modules only. Certificate generation uses OpenSSL (Git for Windows includes it). Running `node sync-server\gen-cert.mjs` directly needs `openssl` on `PATH`; on Windows, add Git for Windows's `usr\bin` directory (usually `C:\Program Files\Git\usr\bin`) to `PATH` for that terminal if needed. `start.ps1` searches common Git/OpenSSL install locations itself and can generate a missing certificate, writing the generator output, including the fingerprint, to `sync-server\logs\start.log`. The certificate and private key go to `sync-server\tls\`, which is git-ignored; keep `key.pem` private. `start.ps1` reports success only after a health check passes, uses port 7788 by default, and accepts `-Port` or `SYNC_PORT` for another port. It does not restart an instance that is already running. Data is stored in `sync-server/data/sync-data.json`; start/stop results are logged to `sync-server\logs\start.log`.

To see the server's own output, run it in the foreground instead:

```powershell
node sync-server/server.mjs --tls-cert sync-server\tls\cert.pem --tls-key sync-server\tls\key.pem
```

Without the certificate options the server can run plaintext HTTP for loopback debugging, but Android rejects plaintext non-loopback addresses. Keep HTTPS for any phone connection.

### Open the service to the LAN

By default the service listens only on `127.0.0.1:7788`, so other devices cannot reach it. To allow phones on the same LAN, stop the running instance if necessary, create a passphrase file, and start in LAN mode:

```powershell
.\sync-server\stop.ps1
New-Item -ItemType Directory -Force .secrets | Out-Null
[System.IO.File]::WriteAllText("$PWD\.secrets\sync-token.txt", [guid]::NewGuid().ToString('N'))
.\sync-server\start.ps1 -Lan
```

LAN mode is off by default and requires a passphrase. `-Lan` uses `-Token` if given, otherwise the `SYNC_TOKEN` environment variable, otherwise the first line of `.secrets\sync-token.txt`; with none of them the script refuses to start. The passphrase stays out of the server log, and the log says `已对局域网开放` (opened to the LAN) when it worked. Clients must use an HTTPS address for anything outside loopback; non-loopback plain `http://` is rejected by the app.

A command-line `-Lan` lasts only for that launch. To open the service to the LAN on every logon, set `lan` in `sync-server\host.config.json`; see [the reference](sync-server/README.md#局域网模式). For a reverse proxy, port mapping or domain, set `--public-host` (or `-PublicHost` when using the script) so pairing codes contain an address the phone can actually reach.

### Connect a browser or phone

For browser use on the same computer, the simplest path is the [local web service](#local-web-service) page at <http://127.0.0.1:7789/>. Open Settings → Devices & sync → **Multi-device sync** and leave **Sync server URL** empty: the page forwards `/sync/api/*` to `https://127.0.0.1:7788` through the local service and never exposes the self-signed certificate to the browser. A typed URL always takes precedence. For an Android device or another server, continue below.

**Android certificate pinning.** The Android app rejects a self-signed HTTPS certificate unless its SHA-256 fingerprint is pinned on the device. It does not trust the first certificate it sees (no trust on first use); the fingerprint must be copied or scanned explicitly. The fingerprint is the 64-character lowercase hexadecimal value printed by `gen-cert.mjs` and the server startup log, returned as `certFingerprint` by the server, and shown with a copy button on the computer's sync settings page.

On the phone, open Settings → Devices & sync → **Multi-device sync**, enter the HTTPS server address (for example `https://192.168.1.5:7788`) and a device name, then paste the fingerprint into **Server certificate fingerprint** and press **Save fingerprint**. Colons, spaces and upper-case letters are accepted. Until a fingerprint is saved, Android blocks the connection and the app explains this before attempting a request. Browsers cannot pin certificates; the local web service checks the CA file for you, or a browser uses its own trust store. Running `node sync-server\gen-cert.mjs --force` creates a new certificate and fingerprint, so every phone must save the new one again.

**Groups and pairing.** The first device creates a sync group; other devices join it with an 8-character one-time code. Once the browser is connected, use **Create group** (or **Join group** with a code); after the first sync, changes run automatically in the background, and **Sync now** forces one immediately.

For the easiest phone setup, after creating the group press **Create pairing code** / **Generate pairing code**. The computer page shows a QR code and a **Copy pairing string** action. On the phone open Settings → Devices & sync → **Pair by QR code** and choose **Scan QR code**, pick a QR image from the gallery if scanning is difficult or there is no camera, or paste the copied `deepseek-sync://pair?...` string. Check the address, pairing code, certificate fingerprint and expiry in the confirmation card, then tap **Pair and join**. A browser can only paste the pairing string; scanning and image picking require the APK.

The QR code contains the server address, the one-time pairing code and the certificate fingerprint, so one scan sets up all three. It is a complete join credential for 10 minutes: do not screenshot it, share it, or put it into an online QR generator. The page withdraws the code at expiry and offers to regenerate it. The server will not draw a usable code when the phone cannot reach it. With the default loopback-only start, run the LAN steps above; without a certificate, generate one first. A phone whose camera permission is denied, or that has no camera, can still use image picking or pasted text.

### Phone as a sync host

The APK can also be the sync server itself, without a computer. In Android Settings → Devices & sync → **This device as host**, turn on **Data host**. The default port is 8788. This panel can change the port, show and copy the phone's certificate fingerprint, create a group, issue a one-time pairing code or QR code for other devices, and set an optional master passphrase (at least 8 characters). When the passphrase is set, LAN requests without a device token get 401 except `/api/health` and the bootstrap routes needed to look up or join a group with a pairing code.

The phone's own browser data is synchronised with its host in both directions, so chats already on the phone appear to other members, and changes pulled from them come back to the phone. Other devices join by scanning the phone's QR code or entering its address, code and fingerprint. The host runs as a foreground service with a persistent notification; closing the app or swiping its task away does not stop it. Use the notification's stop action or turn off Data host in Settings to stop it and free the port. The phone host is available only in the APK, not in a browser.

## Local web service

`local-server/` is another zero-dependency Node service. It serves the built frontend at <http://127.0.0.1:7789/> and keeps the API key on the server: the browser calls same-origin proxy routes, and the server adds the key. It also proxies sync requests and can fetch public web pages as Markdown for link reading.

```powershell
pnpm --config.shell-emulator=true build:web   # build the frontend WITHOUT a baked key into dist/
.\local-server\start.ps1                      # start; succeeds only after /api/health passes
.\local-server\stop.ps1                       # stop by port
```

Open <http://127.0.0.1:7789/>. Set `PORT` to change the port.

- **API key:** `DS_API_KEY` takes precedence, then the first line of `.secrets\api-key.txt` (git-ignored). With neither, the static page still opens but API proxy calls return 503 with instructions. `/api/health` reports only whether a key is configured, never the key itself. The browser receives no key: the server injects it on the way to the API.
- **Loopback only:** the service refuses a non-loopback `HOST` such as `0.0.0.0`. It lends its server-side key to requests from that page, so it must not be exposed to a LAN.
- **Request protections:** proxy routes check `Origin` and `Host` so another website cannot spend the local key; request bodies are capped at 20 MB (32 MB on the sync route). The page fetcher only accepts public `http`/`https` addresses, rejects loopback, private-network and metadata addresses, and caps size, time, redirects and charset.
- **Sync:** with `sync-server` running on 7788, `/sync/api/*` forwards to it. A blank Sync server URL uses this route. In LAN mode, when a request has no credential, the proxy supplies the passphrase from `.secrets\sync-token.txt` (fallback `SYNC_TOKEN`); if the sync service is down, the settings page says it is not running. `SYNC_UPSTREAM` overrides the sync-service address this local proxy forwards to; it accepts only a loopback `http://` or `https://` URL. It is an address setting only: do not put a username, password or token in the URL.
- **Built-in key warning:** if the page is served from a default `build` that contains a baked key, a dismissible yellow banner warns that the built-in key is meant for this machine only. `build:web` artifacts contain no key and show no banner.
- **Windows autostart (optional local setup):** the scripts do not create a startup entry. An existing `%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\deepseek-chat-web.vbs` can launch `local-server\start.ps1` at logon through windowless Windows PowerShell 5.1; rename it to `.vbs.disabled` to turn it off. Logs are in `local-server\logs\` (`start.log` and `server.log`). Neither the `.vbs` file nor an installer for it is included in this repository.

## Android APK

The same `dist/` frontend can be packaged as an installable Android app. The APK adds QR scanning and the optional phone host described above. Building needs Windows, PowerShell 7, and the one-time toolchain setup:

```powershell
.\tools\setup-toolchain.ps1                # installs JDK 17, build-tools 35.0.1 and android-35 under %USERPROFILE%\.devtools
pnpm --config.shell-emulator=true build  # build this repository's frontend into dist/
.\tools\build-apk.ps1                     # writes dist-apk\deepseek-chat.apk
.\tools\verify-apk.ps1                    # checks the APK artifact
adb install -r dist-apk\deepseek-chat.apk
```

- **Signing key:** `android\debug.keystore` is git-ignored and is not in the repository. To install over an existing copy, restore its original key. On a fresh setup with no old app to upgrade, run `.\tools\build-apk.ps1 -RegenerateKey` once to create a new key, then back it up. A new key cannot install over an existing build; uninstall first, which deletes that app's local chats.
- **API key at build time:** to embed a key, put it in a single-line, git-ignored `.secrets\api-key.txt` before `pnpm build`. The APK and static site then work immediately after install/opening; a key entered in Settings overrides the baked one. Anyone who has the APK or site can extract a baked key, so only use it on devices you control. `build:web` never embeds a key. When a secret file exists but `dist/` was built without it (for example from `build:web` or an older build), `build-apk.ps1` stops and asks for a fresh default build. If no secret file exists, the script builds a keyless APK and warns; enter the key in Settings after installation.
- **Versioning:** `versionName` comes from `package.json`; `versionCode` is `major*10000 + minor*100 + patch` (0.3.0 → 300). Update `package.json` before a release.
- **Android support and permissions:** `minSdk 26`, `targetSdk 34`. The manifest declares six permissions: `INTERNET`; `CAMERA` for QR scanning (requested the first time scanning is used); `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC` for the phone-host service; `POST_NOTIFICATIONS` for its persistent notification (requested when the host is enabled; denying it only hides the notification); and `WAKE_LOCK` so the host keeps running with the screen off. A camera is not required: devices without one can install the APK, and the scanner falls back to choosing a QR image or pasting a pairing string. Denying the camera permission follows the same fallback.
- **Third-party code:** the APK includes one third-party binary, ZXing core 3.5.3 (Apache-2.0), only to decode QR codes. Its full licence is `android\libs\LICENSE-APACHE-2.0.txt` and must accompany any redistributed APK. Do not modify the jar. Sources, checksums and build details are in [android/libs/README.md](android/libs/README.md) (Chinese).
- **Older WebViews:** where the WebView cannot run the syntax Mermaid needs, diagrams fall back to a plain code block with a localised note explaining that diagrams are not supported in this environment, instead of failing.

## Development

| Command | Purpose |
| --- | --- |
| `pnpm dev` | Start the development server |
| `pnpm build` | Build the static site into `dist/` |
| `pnpm build:web` | Build into `dist/` without a baked key (local web service) |
| `pnpm test` | Run unit tests for the local fetch tool (`node --test`) |
| `pnpm type` | Run TypeScript type checks |
| `pnpm lint` | Lint with oxlint |
| `pnpm format` | Format with oxfmt |

[rspack.config.ts](rspack.config.ts) uses `https://api.deepseek.com` by default. `createConfig({ apiOrigin, devServer })` customises the API origin and development-server proxy. Chat uses the Anthropic-compatible Messages / Files APIs. See the [sync-server reference](sync-server/README.md) for its API and merge rules, and the [history documentation](src/services/chat/history/README.md) for the ZIP format and its conversion rules.

## License

[MIT](LICENSE). The build copies the licence to `dist/LICENSE`; include it when distributing the app. Third-party dependencies remain under their own licences; the APK's ZXing licence is described under [Android APK](#android-apk).
