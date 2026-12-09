# chat-demo

[English](README.md) | 简体中文

基于 DeepSeek API 的静态聊天示例。无需应用后端，浏览器直接请求配置的 API 服务。

点击 [在线体验](https://deepseek-ai.github.io/chat-demo/) 即可使用，也可以前往 [Releases](https://github.com/deepseek-ai/deepseek-chat-demo/releases) 下载压缩包，解压后双击 `index.html` 在本地使用，无需安装或构建。首次使用时，请在设置中填写 API Key。

## 运行

准备 Node.js 22.12+ 和 pnpm：

```sh
git clone https://github.com/deepseek-ai/chat-demo.git
cd chat-demo
pnpm install
pnpm dev
```

打开 http://localhost:8090 。

生成静态产物：

```sh
pnpm build
```

产物位于 `dist/`，可部署到静态服务器，也可直接打开 `dist/index.html`。直接打开时，浏览器和 API 服务需允许 `file://` 页面的存储与跨域请求。

## 功能

- 多会话、自动标题、重命名与删除；编辑提问、重新生成和切换消息分支。
- 流式回答、深度思考（可选低 / 高 / 最高推理强度）、智能搜索、链接阅读与来源引用；支持停止和符合条件的继续生成。
- 输出结束不抢视口：回答结束的那一刻不产生任何滚动动作，只把结束时的阅读位置钉住（正文上方的思考过程自动收起时按需补偿）；此后 `scrollTop` 一直保持到你自己滚动或点按钮。
- 输入框上方右侧的「跳到最新」悬浮按钮：离开底部（自己上翻，或输出被钉在正文首行）时出现，点一下回到底部并恢复跟随；移动端放大到 44px。结束瞬间本来就在底部时它不会凭空冒出来，下一轮输出仍然自动跟随。
- 服务端拒答（`stop_reason: refusal`）时**保留**已下发的思考与正文（协议要求客户端删除，这里按需求改为保留），并在输入框上方常驻一条可关闭的警示横幅；设置 → 通用里可开「服务端拒答时自动用第三方搜索重试」（默认关，走 Tavily 协议、失败静默），重试结果作为同一提问的另一个回答版本。
- 附件上传、粘贴与拖拽。
- Markdown、代码高亮、KaTeX 公式和 Mermaid 图表。
- 对话页输入区可直接选模型与推理强度（与设置 → 通用设置里的两项同一份值，改一处另一处跟着变）；模型列表来自 `GET /models`；可命名的系统提示词库（设置 → 系统提示词，支持按名称与内容搜索）；简体中文与英文、浅色与深色主题、移动端布局、位置设置、历史导入导出。

## 数据

API Key、设置和系统提示词库保存在浏览器 localStorage，会话及附件原件保存在 IndexedDB，本地数据按浏览器用户配置和站点源（origin）隔离。发送对话、上传附件时，相应内容会提交给配置的 API 服务。

设置中的历史导入导出使用 ZIP 格式。导入会在确认并校验成功后替换全部本地会话和附件；导出包含会话与本地可用的图片原件，不包含 API Key、设置或非图片附件原件。格式与保留范围见[历史导入导出](src/services/chat/history/README.md)。

设置 → 数据管理 → 删除所有对话，会在确认后清空全部本地会话、附件原件和未发送的草稿，停止正在生成的回复并回到新对话。API Key 和其他设置保留，已上传到 API 服务的文件不受影响。

## 多端同步（M1）

仓库自带一个零依赖的同步服务与客户端入口，用于在本机或局域网内多台设备之间同步会话与消息。

启动服务（Node.js 22+，只需要内置模块）。Windows 上直接用下面两个脚本：幂等，且只有 `GET /api/health` 报出 `format=chat-demo-sync` 才返回 0：

```powershell
node sync-server\gen-cert.mjs                # 首次：生成自签证书到 sync-server\tls\
.\sync-server\start.ps1                      # 启动（HTTPS，隐藏窗口，端口 7788；用 -Port 或 SYNC_PORT 改）
.\sync-server\stop.ps1                       # 按端口停止，幂等
node sync-server/server.mjs --tls-cert sync-server\tls\cert.pem --tls-key sync-server\tls\key.pem  # 或前台跑，看服务输出
```

日志：`sync-server\logs\start.log`（启停结果）。服务本身只往 stdout 写，start.ps1 刻意不做重定向（原因写在 start.ps1 文件头：一旦重定向，长驻的 node 会占住开机自启的 stderr 文件，下次登录那次自启就变成静默空转）。

默认只监听 `127.0.0.1`，数据写在 `sync-server/data/sync-data.json`；局域网内其它设备要连时用 `--host 0.0.0.0`，保留 TLS、配 `--token`，并把本机 HTTPS 地址填进客户端。客户端在 设置 → 多端同步 里填服务地址（例如 `https://192.168.1.5:7788`）、设备名，然后「测试连接」→「立即同步」。非回环的明文 `http://` 地址会被客户端拒绝。

本机 Web 服务通过 `SYNC_CA_FILE` 信任这张自签证书（`local-server/start.ps1` 会自动找 `sync-server/tls/cert.pem`）；浏览器只访问回环页面，看不到自签证书。页面上的地址留空即可走同源 `/sync/api/*`，由本机服务转发到 `https://127.0.0.1:7788`。

由 `local-server` 托管的浏览器页面（见下一节）可以**留空**：同步自动走同源 `/sync/api/*`，由本机服务转发到 `https://127.0.0.1:7788`，于是手机同步来的会话零配置就能看到。填了地址则优先用填的那台。

**自签 HTTPS 在手机上要多一步：把证书指纹固定到设备里。** 安卓壳对自签证书一律拒绝，只有在设备上固定过服务端证书的 SHA-256 指纹时才放行（`onReceivedSslError` 里其余情况直接 cancel，不允许 TOFU）。这一串 64 位小写十六进制在四个地方完全一致：服务启动日志、`node sync-server/gen-cert.mjs` 的输出、`GET /api/health` 与 `GET /` 的 `certFingerprint`、以及建组/生成配对码响应里的 `certFingerprint`（电脑上的页面会显示它并给一个**复制**按钮）。把它粘贴到 设置 → 多端同步 →「服务端证书指纹」→「保存指纹」：冒号、空格与大小写都会被规范化，页面通过 `window.__dsSync.setTlsPin()` → `Bridge.setSyncTlsPin` 交给原生，写进 SharedPreferences，**进程重启后仍然有效**。没固定之前设置页会显示红字提示，测试连接/同步/建组都会给出明确文案，而不是一句含糊的「连不上服务」。换证书（`gen-cert.mjs --force`）会改变指纹，每台手机都要重新固定一次。阶段 4 起指纹按 `host:port` 分槽存（旧的单槽退为默认/兜底），所以「本机当主机」与「本机连电脑 7788」可以各存各的，见下面阶段 4 那条。浏览器里没有这座桥：网页同步由本机服务校验 CA 文件或浏览器信任链负责。想不拿手机就验「没 pin / 错 pin / 对 pin」三种情况，跑 `node tools/tls-pin-sim.mjs --url https://<主机>:7788 [--pin <指纹>]`（退出码 0 通过 / 2 没 pin 被拒 / 3 指纹不匹配）。

**扫码配对（二维码）**：「同步组」面板里建组或点「生成配对码」后，配对码上方会多一张「扫码配对」卡片 —— 内联 SVG（不是弹窗，手机要对着屏幕扫）、白底黑块、10 分钟倒计时。码里放的是服务端拼好的自描述串 `deepseek-sync://pair?v=1&h=<地址:端口>&c=<配对码>&f=<证书指纹>&x=<过期秒>`：**扫一张码就把服务地址、配对码、证书指纹三件套一起带进手机**，不用再手抄指纹。三条要紧的规矩：

- 它是一次入组的**完整凭据**（等同于密码），有效期 10 分钟、一次性；不要截图外发、不要贴进在线二维码生成器。展示端在 `x` 到期时会把 SVG 从页面上撤掉（换成「已过期 + 重新生成」），避免把人骗去扫一张早就失效的码。
- 二维码里的地址**只能由服务端给**：网页永远在回环上（`127.0.0.1`），拿 `location.origin` 拼出来的地址手机连上去等于连自己。服务端在 `create`/`invite` 的响应里带 `pair.uri`，页面只负责画矩阵。
- **默认部署下这张码画不出来**：`start.ps1` 不传 `--host`，服务只监听回环，卡片会改成一条能照做的命令。要让手机连上来，用局域网模式重启：`node sync-server/server.mjs --host 0.0.0.0 --token <口令>`（局域网**必须**配口令，没口令时服务端直接拒绝启动；反代/端口映射/域名场景再加 `--public-host 192.168.1.5:7788` 指定手机该连哪里）。等价的一步到位写法是 `.\sync-server\start.ps1 -Lan`（默认关闭；口令按 `-Token` > `SYNC_TOKEN` > `.secrets\sync-token.txt` 的顺序找，三处都没有就拒绝启动），日志里会明确出现 `已对局域网开放`。中继式部署里手机连不上时，卡片也会给出这条命令而不是给一个连不上的地址。反过来，服务端**没有 TLS 证书**时（`pair.reason` 为 `no-tls`）卡片不会画码，只提示「先在服务端生成证书再配对」—— 手机端对非回环的明文地址是硬拒绝，那种码扫了也白扫。

配对串的解析器只有一份且在 TypeScript 里（`src/services/sync/pairing.ts`，可脱离浏览器测），扫码回填复用它；格式的编解码自检跑 `node tools/pair-qr-sim.mjs`（L1 解析 + L2 矩阵黄金向量 + L4 服务端选地址 + 旧 WebView 回归，退出码 0 通过）与 `node tools/pair-qr-sim.mjs --parse "<串>"`（打印解析出的地址/码/指纹/过期时间）。

**手机这一侧（扫码 / 从图片 / 粘贴串）**：设置 → 多端同步 → 「扫码配对」卡片，三条路都走同一个解析器，成功后弹一张确认卡，把「服务地址 / 配对码 / 证书指纹 / 有效期」摊开，点「配对并加入」才真正入组：

1. **扫描二维码**（APK 内才有）：调起原生 `ScanActivity`（Camera2 预览 + ZXing 解码）；拒绝相机权限或设备没有摄像头时，那条路自动降到下面两条，不崩。
2. **从图片选择**：扫码界面里点「从图片选择」，走系统文件选择器取一张二维码图（`BitmapFactory` 解码后交给同一个解码类）。屏幕反光/贴膜扫不出来时用它，也是**没有真机时唯一能走通整条链路的入口**。
3. **粘贴配对串**：把电脑上「复制配对串」得到的 `deepseek-sync://…` 粘进输入框点「解析」。网页版（浏览器）只有这一条路。

顺序是硬要求：**先写证书指纹、再 `joinGroup`**。WebView 在 TLS 握手阶段就拒自签证书，写晚了的表现是「第一下必然失败、第二下就好了」。失败文案按解析器的 `reason` 逐条不同（串太长 / 不是本应用的码 / 版本不认识 / 地址不合法 / 明文非回环 / 配对码字符不对 / 指纹不是 64 位 / 已过期），不是一句笼统的「配对失败」。

解码这一段可以脱离真机验：`.\tools\qr-decode-check.ps1`（UTF-8 BOM 的 .ps1）用 **APK 里同一份 `QrDecode.java`** 在桌面 JVM 上跑 `tools\qr-samples\` 的 4 张固定样本，**两条路径都跑**（`RGBLuminanceSource` 图库路径、带 `rowStride` 填充的 Y 平面相机路径），逐字符比对后再过一遍解析器。样本由 `node tools/qr-samples/generate.mjs` 用页面同一个编码器生成（含本项目的配对串与一张反例）。

数据文件被外部更新后**不需要重启 sync-server**：它在 `/api/health`、`/api/state`、`POST /api/sync` 处理前先 stat 一次，发现被别处写过就重读并按 LWW 并进内存——手工改过或另一个实例写过的会话因此立刻能在浏览器看到。

开机自启：`%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\deepseek-chat-sync.vbs` 每次登录用无窗口的 Windows PowerShell 5.1 跑一次 `sync-server\start.ps1`（与下一节的 Web 服务同一套范式；改名成 `.vbs.disabled` 即关闭，它自己的 stderr 落在 `sync-server\logs\autostart.err.log`）。自启时只监听 `127.0.0.1:7788`，手机连不进来；**只有显式用 `--host 0.0.0.0 --token <口令>` 重启时它才监听局域网**，那时手机直接连这个 HTTPS 端口（见下面的扫码配对）。

同步按记录粒度做 LWW：两边独有的记录都会保留，同一条记录两端都改过时保留最后修改的那一版；删除用墓碑同步，不会被另一端拉回来；分支树字段（`parentId` / `selectedChildId` / `rootMessageId`）原样同步。附件只同步文件信息，不含原件。

同步的记录共五种：`session`、`message`、`settings`（除 API Key 外的设置整份一条，最新的整份覆盖旧的）、`prompt`（提示词逐条一条记录，删除走墓碑）、`prompt-selection`（当前选中的提示词，一条记录；远端选中的 id 在本机还不存在时先回落默认，等它同步过来自动生效）。**API Key、设备 id 与设备名永远不同步**，只留在各设备本机，远端记录也盖不到它们。协议版本为 **2**：v1 客户端连 v2 服务端会拒绝同步，v2 客户端连 v1 服务端会收到 400（两边一起升级）。只有会话与消息的老数据文件可以直接用。接口与冲突规则见 [sync-server/README.md](sync-server/README.md)。

## 本机 Web 服务（浏览器访问 + 开机自启）

`local-server/` 是一个零依赖的 Node 服务（只用内置模块）：把 `dist/` 静态托管给浏览器；把 `/anthropic/*` 与 `/models` 反向代理到 `https://api.deepseek.com`；提供 `GET /tools/fetch?url=…`（匿名抓取网页正文并转 Markdown，SSRF 只允许 http/https 公网地址、拒绝回环/私有网段/云元数据，带体积、超时、重定向与字符集上限）；把 `/sync/api/*` 反向代理到同步服务（默认 `127.0.0.1:7788`，可用 `SYNC_UPSTREAM` 改）。**API key 只存在服务端**，浏览器产物里一个字都没有。

```powershell
pnpm --config.shell-emulator=true build:web   # 构建不含内置 key 的前端产物 -> dist/
.\local-server\start.ps1                      # 启动：/api/health 自检通过才返回 0
.\local-server\stop.ps1                       # 停止：按端口找 PID，幂等
```

浏览器打开 <http://127.0.0.1:7789/>（端口可用 `PORT` 环境变量改）。

- 端口 7789，只监听 `127.0.0.1`。`HOST=0.0.0.0` 之类的非回环地址会被直接拒绝启动：本服务把服务端的 key 借给页面用，对局域网开放等于把 key 交给同网段的任何设备，要这么用必须先有口令/鉴权机制（本期没做）。
- key 来源：环境变量 `DS_API_KEY` 优先，其次 `.secrets\api-key.txt`（单行，已被 .gitignore 忽略）。两处都没有时服务照常启动，静态页面能开，代理路由返回 503 并说明怎么配；`GET /api/health` 里只有 `keyConfigured: true/false`，不回显 key。
- 为什么 key 不进前端：`dist/` 是明文静态资源，谁拿到 JS 谁就拿到 key。所以网页版改成「浏览器不带鉴权头，服务端注入 `x-api-key`」：`src/services/localService.ts` 启动时探测 `GET /api/health`，命中就改用相对路径 `/anthropic/...`；APK（`https://dsapp.local`）与 `file://` 下探测直接为 false，行为与以前一致，不需要第二套构建产物。
- 跨站防护：代理路由校验 `Origin`（存在且与本服务不同源 → 403，挡「任意网页借 127.0.0.1 白嫖 key」）与 `Host`（只认回环，挡 DNS rebinding）；请求体上限 20 MB，超限 413（同步路由是 32 MB，与 sync-server 一致）。
- 同步路由：`/sync/api/{health,state,sync}` → `https://127.0.0.1:7788/api/{health,state,sync}`，方法、请求体与口令头原样透传；请求没带 `Authorization` / `X-Sync-Token` 时补一个 `Bearer <口令>`（读 `.secrets/sync-token.txt` 首行，其次 `SYNC_TOKEN`）—— 局域网模式下 7788 的 `/api/*` 全要口令，页面这边因此不用手抄口令，自带设备令牌时一律不动它；`SYNC_UPSTREAM` 只允许指向回环地址。上游是自签证书时用 `SYNC_CA_FILE`（推荐）或 `SYNC_FINGERPRINT` 做校验。同步服务没起来时这条路由回 **502** 并带中文原因（`{"error":{"type":"sync_upstream_down",…}}`），设置页显示「同步服务未启动」而不是裸 fetch 错。
- 开机自启：`%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\deepseek-chat-web.vbs` 用无窗口的 Windows PowerShell 5.1 调 `local-server\start.ps1`（与 `dsh-desktop-autostart.vbs` 同一套范式：双日志、改扩展名即禁用）。关掉自启就把该文件改名成 `.vbs.disabled`。日志在 `local-server\logs\`：`start.log`（启停结果）、`server.log`（服务日志，2 MB 轮转）。
- 用默认 `build`（带 key）的产物起服务时，页面顶部会出现一条可关闭的黄色提示条「当前页面携带内置 API Key，仅建议本机自用」——提醒这份产物把 key 发给每个能打开页面的人；`build:web` 的产物没有这条。
- ⚠ `build:web` 产出的 `dist/` **不含 key**。打 APK 前必须用默认的 `pnpm --config.shell-emulator=true build` 重新构建，否则 `tools\build-apk.ps1` 第 0 步会拦住并提示这条命令（不会静默打出一个没 key 的包）。

## 安卓 APK

同一份 `dist/` 也可以打成可安装的 APK：前端资源放进 APK 的 assets，由 WebView 以虚拟源 `https://dsapp.local` 供给（真正的安全源，localStorage 与 IndexedDB 都可用）。零 Gradle、零 Maven，链路是 aapt2 → javac → d8 → jar → zipalign → apksigner，由 `tools/build-apk.ps1` 驱动（Windows，PowerShell 7）。

```powershell
.\tools\setup-toolchain.ps1                     # 一次性：JDK 17 + build-tools 35.0.1 + android-35 装到 %USERPROFILE%\.devtools
pnpm --config.shell-emulator=true build       # 前端 -> dist/
.\tools\build-apk.ps1                          # -> dist-apk\deepseek-chat.apk
.\tools\verify-apk.ps1                         # 产物校验
adb install -r dist-apk\deepseek-chat.apk
```

- API Key **可以在构建期写入产物**：把 key 放进 `.secrets/api-key.txt`（单行，已被 .gitignore 忽略），下一次 `pnpm build` 会把它注入主包 —— 这样 APK 与网页版装好/打开即可用，不必先配置。没有该文件时构建回退到原流程：在设置里填，存在应用源的 localStorage 里。设置里手填的 key 始终优先于内置值，`tools\verify-apk.ps1` 会把包里的 key 与密钥文件比对（日志只打指纹，不打 key 本身）。**本机 Web 服务用的 `build:web` 刻意不注入 key**（见上一节），打 APK 时要用默认的 `pnpm build`。
- 包名沿用 `ds.app`，签名私钥是 `android\debug.keystore`（已 gitignore），因此新包能**覆盖升级**已装版本。丢了这份私钥就只能先卸载，本地聊天记录会一起丢。
- `versionName` 取自 `package.json`；`versionCode` 按 `major*10000 + minor*100 + patch` 折算（0.3.0 → 300）。发版前先改 `package.json`。
- `minSdk 26`、`targetSdk 34`（升到 35 会被 Android 15 强制 edge-to-edge），权限**正好六条**：`INTERNET`、`CAMERA`（扫码配对，dangerous 级，**第一次点「扫描二维码」时才弹系统对话框**）、`FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_DATA_SYNC`（阶段 3 的手机主机常驻前台服务，后者是 Android 14 起 dataSync 类型必需）、`POST_NOTIFICATIONS`（Android 13+ 的常驻通知，**开主机时才申请**，拒绝不影响功能，只是系统不画那条通知）、`WAKE_LOCK`（主机运行期间持一把 `PARTIAL_WAKE_LOCK`，锁屏后 CPU 仍能调度 accept 线程）。相机不是安装前提：清单里 `uses-feature android.hardware.camera required="false"`，没有摄像头的设备照样能装，扫码界面会直接给「从图片选择」；拒绝授权也不崩，同一条路照走。`tools\verify-apk.ps1` 对「正好 6 条 / 每条权限 / 相机非必需 / Service 的 foregroundServiceType 与 stopWithTask」各有断言（共 43 项）。
- **唯一的第三方二进制**：`android\libs\zxing-core-3.5.3.jar`（Apache-2.0，只用来把相机帧/图片解成二维码字符串，见 [android/libs/README.md](android/libs/README.md)）。这是「不引任何第三方库（含 AndroidX）」这条原则的**唯一例外**：它是 plain jar（无 AAR、无资源、无传递依赖），只需在 `tools\build-apk.ps1` 的 `javac -classpath` 与 `d8` 输入里带上，零 Gradle 约束完全保住。代价是 `classes.dex` 从 42 KB 涨到约 590 KB（APK 内压缩后 +274 KB），APK 整体 1.87 → 2.15 MB；阶段 2 的 M4（`ScanActivity` + `QrDecode`）在这个基础上再加约 22 KB dex。手机当数据主机的类（`android/java/ds/app/host/` 与前台服务 `HostService`，见下两条）把它推到 **660.6 KB**（阶段 1 的证书类 27.3 KB、阶段 2 的协议类 47.7 KB、阶段 3 的前台服务与运行时 12.1 KB 都是单包上限，全包里会与已有类共享常量池）。许可全文随包放在 `android\libs\LICENSE-APACHE-2.0.txt`（Apache-2.0 第 4 条要求随分发附带），分发 APK 时请一并保留。
- `android/` 是壳层：`MainActivity.java`（assets 供给、外链、选文件、SAF 导出、返回键、数据主机开关）、`shell.js`（页面侧补丁：返回键、blob 导出、旧 WebView 的运行时 polyfill、`window.__dsHost`；由 `serveAsset` 插成入口 HTML `<head>` 最前面的同步脚本，先于 defer 主包执行）、`host/`（手机当数据主机：证书、TLS 服务与同步协议）、`res/`、`AndroidManifest.xml`。阶段 3 起清单里多了一个 `<service android:name="ds.app.HostService">`（`foregroundServiceType="dataSync"`、`stopWithTask="false"`）与四条权限；`src/` 里多了一个「设置 → 手机主机」面板（`HostSettings.tsx` + `services/sync/phoneHost.ts`，浏览器里不出现）。
- **手机当数据主机（阶段 1 骨架 + 阶段 2 协议）**：`android/java/ds/app/host/` 里是自签 X.509 v3 生成器（`SelfSignedCert.java` + 约 300 行 DER 写入器 `Der.java` —— `android.jar` 里没有 `sun.security.x509`，BouncyCastle 又是 4 MB，所以 DER 手写；只引 JDK 自带能力）、一个 400 行的极简 JSON 编解码器（`Json.java`：桌面 JDK 没有 `org.json`，而这个仓库不引第三方库）与协议层：`HostServer.java`（TLS + HTTP/1.1 + 路由与鉴权）、`SyncRecords.java`（normalize / LWW / 墓碑，逐条对应电脑版）、`SyncStore.java`（记录库与原子落盘，文件格式与 `sync-data.json` 相同）、`HostGroup.java`（组 / 一次性配对码 / 设备令牌）、`PairTarget.java`（配对串与网卡地址选择）。端点与电脑版 `sync-server` 同名同义：`GET /api/health`、`GET /api/state`、`POST /api/sync`（LWW + 墓碑 + `409 epoch_stale`）、`/api/group/{create,join,invite,host,revoke}`；默认端口 8788；鉴权复用 `group.json` 里的设备令牌（服务端只存 SHA-256，配对码 10 分钟一次性）。**监听 0.0.0.0 时（手机上就是如此）除 `/api/health` 与引导用的组路由外一律要令牌**，局域网来源得先入组或带主口令 —— 这一点比电脑版（回环 + 没设口令时全开）刻意收紧。对拍脚本 `tools\host-sync-check.ps1` 把**同一份源码**编译到桌面 JVM，与电脑版 `sync-server` 发同一串 47 个请求（空库 / 新增 / 更新 / 时间相等 / 墓碑 / epoch 冲突 / 400·401·403·409·413 / Origin / OPTIONS），把每次运行必变的字段归一化后逐字段深比较（659 个叶子字段），再加 LWW、墓碑、epoch、令牌只存 hash 等语义断言，共 169 项。`MainActivity` 把 `startHost()` / `stopHost()` / `getHostStatus()` / `setHostMasterToken()` 与阶段 3 新增的 `setHostPort()` / `hostGroup()` / `hostCreateGroup()` / `hostInvite()` / `hostRevoke()`（阶段 4 又加了 `hostImportRecords()` / `hostExportState()`，见下一条）挂到 `__DS_BRIDGE__`（`shell.js` 里包成 `window.__dsHost`），端口、证书指纹、主口令、"想不想开着"与本机设备 id/令牌写进 `SharedPreferences`（`HostPrefs`，键名沿用阶段 1/2）。**阶段 3 起主机由前台 Service 持有**：`HostService`（`START_STICKY` + `stopWithTask="false"` + 常驻通知「手机同步主机运行中 · 端口 8788」+「停止」动作 + `PARTIAL_WAKE_LOCK`），实例归 `HostRuntime` 所有，所以 Activity 销毁、任务被划掉都不影响监听；进程被系统杀掉后系统重建 Service，`host_enabled` 为真就自动恢复监听。指纹口径与 `sync-server/cert-fingerprint.mjs` 逐字节一致（整张 DER 的 SHA-256、64 位小写十六进制、无分隔符），手机当主机时配对串里的 `f=` 就是它。手机上验不了 DER 也跑不了电脑版，所以 `tools\host-cert-check.ps1`（证书/TLS，46 项）与 `tools\host-sync-check.ps1`（协议对拍，169 项）都用同一份源码在桌面 JVM 上跑，再配真 `openssl` + 真 `curl` 判定。开关的正式入口是设置页「手机主机」（开关 / 端口 / 证书指纹与复制 / 当前组与成员 / 配对码 + 二维码 / 主口令），调试入口仍在：`adb shell am start -n ds.app/.MainActivity --ez host true --ez hostPanel true` 会在页面上方显示一枚「数据主机」按钮（不加 extra 就看不见），验收脚本走这条。
- **阶段 4：本机数据 ↔ 本机主机（方案 B）＋ 多 pin 槽**：阶段 3 结束时主机只是一台「能收别人数据、自己没数据」的服务器 —— A 的 IndexedDB 从不进主机（于是别的手机拉下来是 0 条），主机里的记录也从不回 A 的界面。阶段 4 补上这根线，做法是**原生直接读写 SyncStore**而不是「页面当自己主机的客户端」（后者要把设备令牌搬进 JS、还会把证书 pin 钉成自己那张，本机就不能再连电脑 7788）：
  - 原生：`HostServer` 新增两个本机内部端点 `POST /api/host/import`（分批收记录、逐条 LWW 合并、`includeState` 为真时回合并后的权威全量）与 `GET /api/host/export`（导出全量，形状同 `/api/state`），实现与桥共用同一份 `doImport` / `doExport`；**鉴权另立一道**：必须是回环来源（`peer.isLoopbackAddress`）**且**带本机内部口令（`HostPrefs.localToken()` 首次随机生成 32 位十六进制并落盘，经 `HostRuntime.start(…, localToken, …)` 传给 `HostServer`），两者缺一即 401 —— 局域网设备即使拿到口令也进不来。`MainActivity` 桥上新加 `hostImportRecords(json)` / `hostExportState()`，`shell.js` 包成 `window.__dsHost.importRecords/exportState`。
  - 页面：`src/services/sync/localHost.ts` 的 `runLocalHostSync()` 就是这根线 —— 拉主机全量 → `planMerge` → 分批推（按条数 250 + 体积 512 KB 双上限切批，最后一批带 `includeState`）→ `collapseDeletedSessions` → `selectPulledRecords` → `applyPulledRecords` / `applyPulledLocalRecords` → `saveSnapshots`，与 `engine.runSync` **同一份合并规则**（`buildLocalRecords` / `planMerge` / `applyPulledRecords` 全来自 `merge.ts`，`selectPulledRecords` 是本轮从 `engine` 里提出来的公共函数，两条链路因此不会再长出两套略有差异的判断）。`auto.ts` 一轮里按「先本机主机、后远端 HTTP」串行跑两条链路（两条写同一份记账，并行会互相覆盖），设置页开主机/建组后立刻 `requestAutoSync()` 补一拍。
  - 去重：主机按 `kind:id` 主键 + LWW 合并，A 推上去的记录下一轮再推就落在 `rejected` 里；A 把合并结果写回记账（`chat-demo-sync/records` 的 updatedAt + 内容指纹），`buildLocalRecords` 看到指纹相同就沿用同一个 updatedAt，于是不会被当成「本地新改动」反复推。删除走墓碑（`deletedAt` 参与比较），只发生一次，也不会被旧数据复活。
  - 多 pin 槽：`MainActivity` 从「一个 `sync_tls_pin`」变成「`sync_tls_pins` 里一张 `host:port → 指纹` 的表 + 原来的单槽当默认/兜底」，`onReceivedSslError` 按 `SslError#getUrl` 查表（查不到回落到单槽）；桥上加 `setSyncTlsPinFor(url, fp)` / `getSyncTlsPinFor(url)`；页面侧 `tls.ts` 的 `readSyncTlsPin(server?)` / `writeSyncTlsPinFor(server, fp)` 同一套规则（`pinKeyFromServer`：主机名小写、IPv6 去方括号、省略端口按 443），旧壳层没有分地址槽时自动退回单槽。于是「本机当主机给 B 连」与「本机连电脑 7788」两条链路的 pin 各存各的。
  - 桌面验证：`node tools/local-host-check.mjs`（49 项）把两端都搬到电脑上跑真代码 —— 主机侧用与 APK 同一份 `host/*.java` 起真 TLS 服务，页面侧用 `tsc` 把 `protocol.ts` + `merge.ts` 编出来直接调，断言「A 的数据进主机 / 再推一轮不翻倍 / 只推增量 / B 能拉到 A 的会话 / A 能看到 B 的会话 / 墓碑双向传 / sync-data.json 与内存一致 / 四种 pin 判据 / 非回环来源 401」；`node tools/tls-pin-sim.mjs --self-test` 另有 6 项只验取值规则。真机那 6 条仍要用户配合，见 `.dsh\.project\deepseek-chat-手机主机\STATUS.md`。

- 旧 WebView（实测 WebView 91）缺 Mermaid 依赖需要的新语法（产物里有 `class` 静态块），解析到那个 chunk 时会抛 SyntaxError。`src/services/markdown/mermaid.ts` 因此先做能力探测：不支持时图表按普通代码块显示并标注「当前环境不支持图表渲染」，连 mermaid 的 chunk 都不请求；支持时行为不变（照旧懒加载）。

## 开发

| 命令          | 用途                |
| ------------- | ------------------- |
| `pnpm dev`    | 启动开发服务器      |
| `pnpm build`  | 构建到 `dist/`      |
| `pnpm build:web` | 构建到 `dist/`，不含内置 key（本机 Web 服务用） |
| `pnpm test`   | 单元测试（`node --test`，覆盖本机抓取工具的 SSRF 与解析） |
| `pnpm type`   | TypeScript 类型检查 |
| `pnpm lint`   | oxlint 检查         |
| `pnpm format` | oxfmt 格式化        |

[rspack.config.ts](rspack.config.ts) 默认连接 `https://api.deepseek.com`。`createConfig({ apiOrigin, devServer })` 支持自定义 API 地址和开发服务器代理。

聊天默认使用 `deepseek-flash`，可在对话页输入区或设置 → 通用设置里切换模型（两处改的是同一个设置）；推理强度按 `output_config.effort` 传 `low` / `high` / `max`（默认 `high`），关闭深度思考时不传该字段。每次请求还带 `max_tokens`：不传时服务端非思考模式按 8192 截停，长回答会被无声砍断；取值是该模型的 `max_output_tokens`（`GET /models`）封顶 64K（见 [src/services/models.ts](src/services/models.ts)），拉不到模型列表时回退 32K，且该额度包含思考 token。真撞上上限的回复 `stop_reason` 为 `max_tokens`，回答下方给一行截断提示，点「继续生成」可接着补全。通过 Anthropic 兼容的 Messages / Files API 通信。请求的 `system` 字段取自设置 → 系统提示词里选中的那条（未选中时用内置默认项），切换只影响之后的请求，不改写已保存的消息。请求使用搜索、链接阅读、标题和 `latest_reminder` 等扩展，接入服务需支持相应能力。附件实际支持的格式以服务端校验为准。

这些扩展能力是**按模型**的：服务端在模型不支持时回 400（「… are unavailable for model …」），`GET /models` 并不返回这类能力。客户端因此按模型在本地记一张能力表（[src/services/modelCapabilities.ts](src/services/modelCapabilities.ts)），联网能力分三档降级，**尽量不把 400 抛给用户**：

1. **deepseek 档**（默认，如 `deepseek-flash`）：声明 DeepSeek 扩展工具 —— `deepseek_read_url`（恒开）+ `deepseek_web_search`（智能搜索开关）。
2. **standard 档**：模型拒绝扩展工具时自动换用 Anthropic 标准搜索工具 `web_search_20250305`（`max_uses: 3`），**联网照旧、开关不变灰**；链接阅读改由本机服务的 `GET /tools/fetch?url=…` 代抓正文后拼进本轮提问。
3. **none 档**：连标准工具也被拒的模型才彻底关联网：不再声明 `tools`、搜索开关置灰，并在回答下方给一行淡提示（「已关闭联网：当前模型不支持」）。点一下灰掉的开关会清掉能力记录、重新探测一次。

自动标题与 `latest_reminder` 的降级与上面的档位无关，按模型各自判断：标题改用提问正文兜一个本地标题；`latest_reminder` 改为在 `system` 末尾补一行「当前时间 / 星期 / 时区」（一天之内内容不变，不破坏 system 前缀缓存，也不进入 `messages`）。能力表只存本机、不参与同步。

```text
src/
  app/                 应用布局、主题与全局样式
  components/          聊天、设置、Markdown 等界面组件
  i18n/                中英文文案
  services/
    api/               API 请求、SSE 与协议类型
    chat/              会话、消息分支、本地存储与历史导入导出
    markdown/          Markdown 解析、代码高亮与图表
    sync/              多端同步（HTTPS 通道）；
                       设置 / 提示词 / 选中项的落地在 sync/local.ts
  utils/               通用工具
```

## 许可证

[MIT](LICENSE)。构建会将许可证复制到 `dist/LICENSE`，分发时请一并保留；第三方依赖遵循各自的许可证。
