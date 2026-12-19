# deepseek-chat（非官方多端版）

[English](README.md) | 简体中文

DeepSeek Chat 是一个通过 DeepSeek API 聊天的客户端。既可以作为静态前端直接在浏览器里使用，也可以安装为 Android 应用。本仓还提供本机 Web 服务、在自有电脑或局域网内使用的多端同步，以及 Android 手机充当同步主机的模式。

## 官方上游与本仓

本仓**不是 DeepSeek 官方仓库**，而是在官方开源项目 [deepseek-ai/chat-demo](https://github.com/deepseek-ai/chat-demo)（MIT）基础上继续修改、由个人维护的非官方版本。下面两个链接属于官方上游：

- [在线体验](https://deepseek-ai.github.io/chat-demo/)
- [官方上游 Releases](https://github.com/deepseek-ai/deepseek-chat-demo/releases)

这两个入口由上游构建和发布，不包含本仓的同步服务、本机 Web 服务、手机主机或 APK 打包链。本仓目前没有托管在线站点，也没有预编译 Release，请按下文自行构建。

上游 README 列出的官方能力包括多会话、流式回答、深度思考、联网搜索与链接阅读、附件、语音输入与朗读、Markdown/KaTeX/Mermaid、语言与主题、历史导入导出等。本仓从这套聊天前端出发，但功能和改动以本仓为准：**本仓已移除语音输入和朗读**；多端同步、本机 Web 服务、手机主机和 APK 打包由本仓维护，不属于上游能力。下面[能做什么](#能做什么)介绍的是本仓构建的实际行为。

## 快速开始（浏览器）

需要 Node.js 22.12+ 和 pnpm。在终端中运行：

```sh
git clone https://github.com/liuyun847/deepseek-chat.git
cd deepseek-chat
pnpm install
pnpm dev
```

打开 <http://localhost:8090>。若产物没有内置 API Key，首次聊天前请在设置里填写。

生成静态站点：

```sh
pnpm build
```

产物位于 `dist/`，可部署到静态服务器，也可直接打开 `dist/index.html`。直接打开时，浏览器需要允许 `file://` 页面使用本地存储，API 服务也需要允许该来源的跨域请求。若希望把 API Key 留在本机服务端而不放进浏览器，请使用[本机 Web 服务](#本机-web-服务)。

## 能做什么

- **聊天管理：** 保留多个会话并自动起标题，重命名或删除会话；可以修改已发送的消息、重新生成回答，并切换同一提问下的不同回答版本（消息分支）。
- **流式回答与深度思考：** 回答边生成边显示，可中途停止，符合条件的回答可以继续生成。深度思考支持低、高、最高三档推理强度。输入区的模型与推理强度选择器与设置 → 通用设置里的对应两项修改的是同一份设置；模型列表来自配置的 API 服务。
- **阅读不被打断：** 回答结束时页面不会突然滚到底部；即使上方的思考过程自动收起，正在阅读的文字也留在原处。向上翻离底部后，输入区上方会出现「跳到最新」按钮，点一下回到底部并重新跟随新内容。
- **搜索与链接阅读：** 在所选模型和 API 服务支持时，回答可使用智能搜索、读取链接并显示来源引用。模型拒绝 DeepSeek 扩展工具时，客户端会改用标准搜索；本机 Web 服务可用时，链接阅读还可交给它代抓页面。两条搜索路径都不支持的模型会禁用搜索开关。服务不提供自动标题或日期提醒时，客户端也有本地后备方案。附件的实际支持格式以 API 服务的校验为准。
- **服务端拒答：** 回答被标记为拒答（`stop_reason: refusal`）时，已经显示的思考和正文会保留，输入区上方出现可关闭的警示横幅。设置 → 通用设置 →「服务端拒答时自动用第三方搜索重试」默认关闭；开启后，每次重试消耗 1 次 Tavily 搜索额度，失败不提示，重试结果作为同一提问下的另一个回答版本。
- **附件与内容显示：** 支持上传、粘贴和拖拽附件；可显示 Markdown、代码高亮、KaTeX 公式和 Mermaid 图表。
- **个性化：** 支持简体中文与英文、浅色与深色主题、移动端布局、位置设置、可命名的系统提示词（可按名称或内容搜索；切换只影响之后的请求），以及历史导入导出。

## 数据与存储

API Key、设置和系统提示词库保存在浏览器的 `localStorage`，会话与附件原件保存在 IndexedDB。本地数据按浏览器用户配置和站点源（origin）隔离。发送消息、上传附件等操作会把相应内容提交给配置的 API 服务。

历史导入导出使用 ZIP 压缩包，细节见[历史导入导出](src/services/chat/history/README.md)。导入经确认并校验成功后，会替换全部本地会话和附件；导出包含会话与本地可用的图片原件，不包含 API Key、设置或非图片附件原件。

设置 → 数据管理 →「删除所有对话」在确认后会清空全部本地会话、附件原件和未发送的草稿，停止正在生成的回答并回到新对话；API Key 和其他设置保留，已经上传到 API 服务的文件不会删除。

## 多端同步

`sync-server/` 是一个零依赖的小型 Node 服务，用来在自有电脑或可信局域网内，让多台设备共享聊天记录。它不是托管云服务。

### 会同步什么

- **会同步：** 会话和消息（包括消息分支）、与设备无关的设置，以及每条系统提示词和当前选中的提示词。
- **不会同步：** API Key、设备 ID、设备名。附件原件也不会同步，只同步附件的名称、大小和类型。
- **改动如何合并：** 两端独有的记录都会保留；同一记录两端都改过时，保留最近一次修改。设置按整份记录比较，最新的一份覆盖旧的一份。删除会带上删除标记，所以已删除的会话不会被其它设备重新拉回来。

五种记录、接口、合并规则和协议版本 2 的细节见 [sync-server 参考](sync-server/README.md)。

### 启动同步服务（Windows）

在仓库根目录运行：

```powershell
node sync-server\gen-cert.mjs   # 首次：生成自签 HTTPS 证书
.\sync-server\start.ps1         # 在隐藏窗口启动，默认 https://127.0.0.1:7788
.\sync-server\stop.ps1          # 停止服务
```

服务需要 Node.js 22+，只使用内置模块；生成证书需要 OpenSSL（Git for Windows 自带）。直接运行 `node sync-server\gen-cert.mjs` 时，`openssl` 必须在 `PATH` 中；Windows 上如果命令找不到它，请把 Git for Windows 的 `usr\bin` 目录（默认安装通常在 `C:\Program Files\Git\usr\bin`）加入当前终端的 `PATH`。`start.ps1` 会自己查找常见的 Git/OpenSSL 安装位置，也能在证书缺失时生成证书，并把生成器输出（含指纹）写入 `sync-server\logs\start.log`。证书和私钥写入已由 git 忽略的 `sync-server\tls\`，请妥善保管 `key.pem`，不要外传。`start.ps1` 只有在健康检查通过后才报告成功，默认使用 7788 端口，也可用 `-Port` 或 `SYNC_PORT` 换端口；它不会替你重启已经在运行的实例。数据保存在 `sync-server/data/sync-data.json`，启停结果写入 `sync-server\logs\start.log`。

若想直接看服务自己的输出，可用前台命令代替：

```powershell
node sync-server/server.mjs --tls-cert sync-server\tls\cert.pem --tls-key sync-server\tls\key.pem
```

不传证书参数时，服务仍可运行明文 HTTP，只适合本机调试；Android 会拒绝非回环的明文地址，所以手机连接一律保留 HTTPS。

### 对局域网开放

服务默认只监听 `127.0.0.1:7788`，其它设备连不上。要让同一局域网内的手机访问，请先停掉正在运行的实例（如有），创建一个口令文件，再以局域网模式启动：

```powershell
.\sync-server\stop.ps1
New-Item -ItemType Directory -Force .secrets | Out-Null
[System.IO.File]::WriteAllText("$PWD\.secrets\sync-token.txt", [guid]::NewGuid().ToString('N'))
.\sync-server\start.ps1 -Lan
```

局域网模式默认关闭，并且必须有口令。`-Lan` 依次取 `-Token` 参数、`SYNC_TOKEN` 环境变量、`.secrets\sync-token.txt` 的首行；三处都没有时脚本拒绝启动。口令不会出现在服务日志里，开放成功时日志会显示「已对局域网开放」。客户端连接非回环地址时必须使用 HTTPS，非回环的明文 `http://` 会被应用拒绝。

命令行的 `-Lan` 只在这一次启动生效。若要每次登录都开放局域网，请设置 `sync-server\host.config.json` 里的 `lan`，见[参考文档](sync-server/README.md#局域网模式)。使用反向代理、端口映射或域名时，还要设置 `--public-host`（用脚本时写 `-PublicHost`），让配对码包含手机实际能连到的地址。

### 用浏览器或手机连接

在同一台电脑上用浏览器时，最省事的是打开[本机 Web 服务](#本机-web-服务)提供的 <http://127.0.0.1:7789/>。在设置 → 设备与同步 →「多端同步」中把**同步服务地址**留空：页面通过本机服务把 `/sync/api/*` 转发到 `https://127.0.0.1:7788`，浏览器不会直接处理自签证书。手填地址始终优先；连接 Android 设备或其它服务端时继续看下文。

**Android 证书指纹固定。** Android 应用默认拒绝自签 HTTPS 证书，只有在设备上固定了证书的 SHA-256 指纹才放行。它不会自动信任第一次见到的证书（不是首次使用即信任，trust on first use）；指纹必须由人工复制或扫码带入。指纹是 64 位小写十六进制，可在 `gen-cert.mjs` 的输出、服务启动日志、服务端的 `certFingerprint` 字段里找到，也可在电脑端同步设置页复制。

在手机打开设置 → 设备与同步 →「多端同步」，填写 HTTPS 服务地址（例如 `https://192.168.1.5:7788`）和设备名，再把指纹粘贴到**服务端证书指纹**并按**保存指纹**。粘贴时可以带冒号、空格或大写字母，程序会统一规范化。保存前 Android 会拦住自签连接，应用也会在发起请求前说明原因。浏览器没有固定证书的能力：使用本机 Web 服务时由它校验 CA 文件，直接连接则由浏览器信任库负责。运行 `node sync-server\gen-cert.mjs --force` 会生成新证书和新指纹，每台手机都需要重新保存。

**同步组与配对。** 第一台设备创建同步组，其它设备用 8 位一次性配对码加入。浏览器连上服务后，点**创建组**（已有组则点**加入组**并填配对码）；首次同步之后，本地改动会自动在后台同步，点**立即同步**可以马上执行一轮。

手机最简单的接入方式是扫码。电脑上创建组后，点**创建配对码**或**生成配对码**，页面会显示二维码和**复制配对串**。手机打开设置 → 设备与同步 →「扫码配对」，选**扫描二维码**；扫不清或没有摄像头时，可在扫码界面改选一张二维码图片，或粘贴复制来的 `deepseek-sync://pair?...` 串。核对确认卡片里的服务地址、配对码、证书指纹和有效期，再点**配对并加入**。浏览器只能粘贴配对串，扫码和选图片只在 APK 中提供。

二维码同时包含服务地址、一次性配对码和证书指纹，扫一次就能把三项都带进手机。它相当于一次入组的完整凭据，10 分钟内有效且只能使用一次：不要截图外发，也不要交给在线二维码生成器。过期后页面会撤下旧码，需要重新生成。手机无法直连当前服务时，页面不会画出可用的二维码：默认只监听回环时要先按上面的步骤开启局域网模式；服务没有证书时，要先生成证书。拒绝相机权限或设备没有摄像头时，仍可选用图片或粘贴配对串。

### 手机作为同步主机

APK 也可以自己当同步服务端，不依赖电脑。在 Android 设置 → 设备与同步 →「本机作为主机」中打开**数据主机**，默认端口为 8788。这个面板可以修改端口、查看并复制本机证书指纹、创建组、为其它设备生成一次性配对码或二维码，以及设置可选的**主口令**（至少 8 位）。设置口令后，未持设备令牌的局域网请求会返回 401，但查询健康状态，以及查询组／用配对码入组所必需的引导请求除外。

手机自己的聊天数据会和它的主机双向同步：手机里已有的会话，其它成员能看到；从其它设备拉来的改动也会回到手机。其它设备可以通过扫描手机显示的二维码，或填写手机的地址、配对码和证书指纹加入。主机由前台服务托管，并显示常驻通知；关掉应用界面或从最近任务中划掉任务都不会停止主机。可以在通知里点停止，或到设置里关闭数据主机；停止后端口随之释放。手机主机只在 APK 中提供，浏览器里没有。

## 本机 Web 服务

`local-server/` 是另一个零依赖的 Node 服务：在 <http://127.0.0.1:7789/> 托管构建好的前端，并把 API Key 留在服务端。浏览器只请求同源的代理路由，由服务端补上密钥；它还代理同步请求，也能抓取公开网页并转成 Markdown，供链接阅读使用。

```powershell
pnpm --config.shell-emulator=true build:web   # 构建不含内置 key 的前端到 dist/
.\local-server\start.ps1                      # 启动；/api/health 自检通过才算成功
.\local-server\stop.ps1                       # 按端口停止
```

打开 <http://127.0.0.1:7789/>，可用环境变量 `PORT` 更换端口。

- **API Key：** 优先读环境变量 `DS_API_KEY`，其次读 `.secrets\api-key.txt` 的首行（已被 git 忽略）。两处都没有时静态页面仍可打开，但 API 代理路由会返回 503 并提示如何配置；`/api/health` 只报告是否已配置密钥，不回显密钥。浏览器拿不到 key，由服务端在转发时注入。
- **只监听回环：** 服务拒绝 `0.0.0.0` 这样的非回环 `HOST`。它会把服务端密钥借给该页面使用，因此不能暴露到局域网。
- **请求防护：** 代理路由校验 `Origin` 和 `Host`，防止其它网站借本机服务消耗密钥；请求体上限为 20 MB（同步路由为 32 MB）。网页抓取只接受公网 `http`/`https` 地址，拒绝回环、私有网段和云元数据地址，并限制体积、时间、重定向次数与字符集。
- **同步：** `sync-server` 在 7788 运行时，`/sync/api/*` 会转发给它，同步服务地址留空就走这条路。局域网模式下，请求没带凭证时由代理补上 `.secrets\sync-token.txt`（读不到则用 `SYNC_TOKEN`）里的口令；同步服务没启动时，设置页会直接提示服务未运行。 `SYNC_UPSTREAM` 用来覆盖本机代理转发的同步服务地址，只接受回环地址的 `http://` 或 `https://` URL。这个变量只表示目标地址；不要把用户名、密码或令牌写进 URL。
- **内置密钥提示：** 用默认 `build` 产物且其中带有内置 key 时，页面顶部会出现可关闭的黄色提示条，提醒内置 key 只适合本机自用；`build:web` 的产物不含 key，也不会显示这条提示。
- **Windows 自启（可选，需自行布置）：** 仓库脚本不会创建开机启动项。若本机已经有 `%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\deepseek-chat-web.vbs`，它可以每次登录时用无窗口的 Windows PowerShell 5.1 调用 `local-server\start.ps1`；把文件改名为 `.vbs.disabled` 即可停用。日志在 `local-server\logs\`（`start.log` 与 `server.log`）。仓库里没有这个 `.vbs` 文件，也没有创建它的安装脚本。

## 安卓 APK

同一份 `dist/` 前端可以打包成可安装的 Android 应用。APK 额外提供二维码扫描和上文的可选手机主机功能。构建需要 Windows、PowerShell 7，并先做一次工具链准备：

```powershell
.\tools\setup-toolchain.ps1                # 一次性安装 JDK 17、build-tools 35.0.1、android-35 到 %USERPROFILE%\.devtools
pnpm --config.shell-emulator=true build  # 构建本仓前端到 dist/
.\tools\build-apk.ps1                     # 输出 dist-apk\deepseek-chat.apk
.\tools\verify-apk.ps1                    # 校验 APK 产物
adb install -r dist-apk\deepseek-chat.apk
```

- **签名密钥：** `android\debug.keystore` 已被 git 忽略，不在仓库里。要覆盖升级已安装的旧版，请放回原来那份密钥。新机器上若没有需要保留的旧应用，首次构建请改用 `.\tools\build-apk.ps1 -RegenerateKey` 生成新密钥，并备份 `android\debug.keystore`。新密钥签出的包不能覆盖旧包，只能先卸载，而卸载会删除该应用的本地聊天记录。
- **构建期内置 API Key（可选）：** 在运行 `pnpm build` 前，把 key 放进单行且被 git 忽略的 `.secrets\api-key.txt`，构建就会把它写入前端；这样做出的 APK 或静态站点打开/安装后即可使用，设置里另填的 key 会覆盖内置值。任何拿到 APK 或静态产物的人都能提取内置 key，所以只应在自己控制的设备上使用。`build:web` 永远不会写入 key。已有密钥文件、但 `dist/` 是在没有它时构建的（例如上次跑的是 `build:web` 或更旧的构建），`build-apk.ps1` 会停下并提示重新运行默认构建。没有密钥文件时，脚本会构建不含 key 的 APK 并给出提示，安装后在设置里填写即可。
- **版本号：** `versionName` 取自 `package.json`；`versionCode` 按 `major*10000 + minor*100 + patch` 计算（例如 0.3.0 → 300）。发版前先更新 `package.json`。
- **Android 版本与权限：** `minSdk 26`、`targetSdk 34`。清单声明六项权限：`INTERNET`；用于扫码的 `CAMERA`（第一次使用扫码时才申请）；用于手机主机服务的 `FOREGROUND_SERVICE` 与 `FOREGROUND_SERVICE_DATA_SYNC`；主机常驻通知使用的 `POST_NOTIFICATIONS`（开启主机时才申请，拒绝只会隐藏该通知）；以及让主机在锁屏后继续运行的 `WAKE_LOCK`。相机不是安装前提：没有摄像头的设备也能安装，扫码界面会退回选择二维码图片或粘贴配对串；拒绝相机权限也走同一后备路径。
- **第三方代码：** APK 只包含一个第三方二进制 ZXing core 3.5.3（Apache-2.0），仅用于解码二维码。完整许可证在 `android\libs\LICENSE-APACHE-2.0.txt`，分发 APK 时必须一并提供；不要修改 jar。来源、校验值与构建接法见 [android/libs/README.md](android/libs/README.md)。
- **较旧的 WebView：** 如果设备的 WebView 不支持 Mermaid 所需的新语法，图表会退回普通代码块，并显示本地化的「当前环境不支持图表渲染」提示，而不是直接失败。

## 开发

| 命令 | 用途 |
| --- | --- |
| `pnpm dev` | 启动开发服务器 |
| `pnpm build` | 构建静态站点到 `dist/` |
| `pnpm build:web` | 构建到 `dist/`，不含内置 key（供本机 Web 服务） |
| `pnpm test` | 运行本机抓取工具的单元测试（`node --test`） |
| `pnpm type` | 运行 TypeScript 类型检查 |
| `pnpm lint` | 用 oxlint 检查 |
| `pnpm format` | 用 oxfmt 格式化 |

[rspack.config.ts](rspack.config.ts) 默认连接 `https://api.deepseek.com`，可用 `createConfig({ apiOrigin, devServer })` 自定义 API 地址与开发服务器代理。聊天通过 Anthropic 兼容的 Messages / Files API 通信。同步服务的接口与合并规则见 [sync-server 参考](sync-server/README.md)，历史 ZIP 的格式与转换规则见[历史文档](src/services/chat/history/README.md)。

## 许可证

[MIT](LICENSE)。构建会把许可证复制到 `dist/LICENSE`，分发应用时请一并保留。第三方依赖遵循各自许可证；APK 所用 ZXing 的许可说明见[安卓 APK](#安卓-apk)。
