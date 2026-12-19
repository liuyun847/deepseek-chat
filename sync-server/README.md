# sync-server：多端同步服务

`sync-server` 是只使用 Node.js 内置模块（`node:http`、`node:https`、`node:fs`、`node:path`）的零依赖本地同步服务。数据存成一个 JSON 文件，客户端通过 HTTPS 拉取全量记录、提交本地变更。它面向个人在自有电脑或可信局域网内同步，当前协议版本为 **2**。

本文写给部署、配对和排查同步服务的人。应用内的正常操作见[根目录 README](../README.md)；接口、记录格式和合并规则在本文后半部分。所有命令默认从仓库根目录运行。

## 快速开始（Windows）

需要 Node.js 22+。生成证书需要 OpenSSL（Git for Windows 自带）；手机连接必须使用 HTTPS。

1. 生成一张自签 HTTPS 证书。首次运行执行：

   ```powershell
   node sync-server\gen-cert.mjs
   ```

   直接运行这条命令时，`openssl` 必须在 `PATH` 中。Windows 上如果找不到它，可把 Git for Windows 的 `usr\bin` 目录（默认安装通常在 `C:\Program Files\Git\usr\bin`）加入当前终端的 `PATH`；也可以直接运行下一步的 `start.ps1`，它会自己查找常见安装位置，并在证书缺失时尝试生成。

证书与私钥写入 `sync-server\tls\`（已被 git 忽略），分别是 `cert.pem` 与 `key.pem`。命令会打印 64 位十六进制指纹；请保管好私钥，不要提交或外传。已有的证书会复用，`--force` 会重新生成并改变指纹。

2. 启动服务：

   ```powershell
   .\sync-server\start.ps1
   ```

   脚本在隐藏窗口启动，默认监听 `https://127.0.0.1:7788`，等健康检查通过后才报告成功；可用 `-Port` 或 `SYNC_PORT` 换端口。`.\sync-server\stop.ps1` 按端口幂等停止。启停结果写在 `sync-server\logs\start.log`。脚本发现实例已在运行时直接返回，不会用新参数重启它。没有指定证书时，脚本会优先使用 `tls\cert.pem` 和 `tls\key.pem`，缺失时在条件允许时自动生成（见[与本机 Web 服务配合](#与本机-web-服务配合)）。

3. 接入设备。在本机浏览器里，本机 Web 服务（`local-server`，默认端口 7789）托管的页面把同步服务地址留空即可，它会转发到 `https://127.0.0.1:7788`。手机或局域网内其它设备见下文的[证书指纹与手机接入](#证书指纹与手机接入)和[组与配对码](#组与配对码)。

想直接看服务自己的日志，可以在前台运行：

```powershell
node sync-server/server.mjs --tls-cert sync-server\tls\cert.pem --tls-key sync-server\tls\key.pem
```

不传 `--tls-cert` 和 `--tls-key` 时，服务可以跑明文 HTTP，仅适合本机调试；局域网明文启动时会警告，而且 Android 拒绝非回环的明文地址。数据默认保存在 `sync-server/data/sync-data.json`，可用 `--data` 修改。

## 证书指纹与手机接入

### 指纹是什么、从哪看

服务端把“证书 DER 的 SHA-256”当作自签证书的身份，格式固定为 **64 位小写十六进制、无分隔符**。同一个值可以从这些地方得到：

| 位置 | 说明 |
| --- | --- |
| `node sync-server\gen-cert.mjs` | 生成或复用证书时都会打印 |
| 服务启动日志 | 打印 `[sync] 证书 SHA-256 指纹：…`；只打印指纹，不打印私钥或证书内容 |
| `GET /api/health`、`GET /` 的 `certFingerprint` | 明文 HTTP 下为 `null` |
| `POST /api/group/create`、`POST /api/group/invite` 的 `certFingerprint` | 建组或生成配对码时返回；电脑页面用它在界面上显示并提供“复制”按钮 |

Android 应用没有“首次使用即信任”（trust on first use，TOFU）：对自签证书一律拒绝，只有在本机固定了匹配的 SHA-256 指纹才放行。自动信任第一次见到的证书会绕过这一步，本应用不采用。因此手机第一次连接前必须由人工复制或扫码带入指纹；接口里的那份主要是给电脑页面显示、复制用的。

### 在手机上保存指纹

1. 在电脑上生成并启动服务，从 `gen-cert.mjs` 的输出或启动日志里记下指纹。也可以用 `local-server` 托管的页面打开 设置 → 设备与同步 →「多端同步」，点「测试连接」后，从界面复制服务端上报的指纹。
2. 在 Android 应用里打开 设置 → 设备与同步 →「多端同步」，服务地址填 `https://<电脑的局域网地址>:7788`（非回环地址只接受 HTTPS），设备名自行填写。
3. 把指纹粘贴到「服务端证书指纹」，点「保存指纹」。冒号、空格和大小写会被规范化，固定结果保存在设备上，重启应用后仍然有效。
4. 点「测试连接」，通过后再创建组或用配对码加入。

还没固定指纹时，设置页会显示红字说明；测试连接、立即同步、创建组或加入组会在发请求前给出明确提示，不会只报一句“连不上”。浏览器没有指纹固定能力：网页经 `local-server` 访问时由它校验 CA 证书，直接访问则交给浏览器信任库。

### 扫码或粘贴配对串加入

电脑上创建组后点「生成配对码」，页面会给出一张含服务地址、一次性配对码和证书指纹的二维码，以及「复制配对串」。手机打开 设置 → 设备与同步 →「多端同步」→「扫码配对」：

- **扫描二维码**（仅 APK）：用相机扫描电脑屏幕上的码。
- **从图片选择**（仅 APK 的扫码界面）：摄像头不可用、权限被拒或屏幕反光时，选择一张二维码图片。
- **粘贴配对串**（网页版唯一入口）：粘贴电脑上复制的 `deepseek-sync://pair?...` 串并点「解析」。

解析成功后，确认卡片会列出服务地址、配对码、证书指纹和有效期；点「配对并加入」才会提交。扫码一次就能把地址、配对码和指纹一起带入，不必手抄指纹。二维码等同于一次入组的完整凭据：10 分钟内有效、只能使用一次，不要截图外发，也不要贴进在线二维码生成器。过期后页面会撤下二维码，需要重新生成。

默认的 `start.ps1` 只监听回环，二维码里的地址手机连不上，此时页面会改给一条可执行的命令，不画无效码。要让手机直接连电脑，先按[局域网模式](#局域网模式)重启为局域网监听；使用反向代理、端口映射或域名时，再用 `--public-host`（用启动脚本时写 `-PublicHost`）指定手机能访问的地址。服务端没有 TLS 证书时同样不画码，先生成证书并用 HTTPS 重启。

### 更换证书

运行 `node sync-server\gen-cert.mjs --force`（或删掉 `sync-server\tls\` 后重新生成）会换掉证书，指纹随之变化。每台手机都要重新保存新指纹；已经保存的旧指纹不再匹配，同步会失败。若 `local-server` 正在使用这张证书，还要重启 `local-server`，让它重新读取证书。

## 启动与局域网

### 局域网模式

默认只监听 `127.0.0.1:7788`，适合本机自用。要让同一局域网里的手机直连，明确开启局域网模式：

```powershell
.\sync-server\stop.ps1
.\sync-server\start.ps1 -Lan
```

局域网模式默认关闭。开放时必须同时设置口令，否则服务拒绝启动；这不是警告，缺少口令时监听非回环地址等于把整库会话交给局域网中的任何设备。脚本按下面的顺序找口令：

1. `-Token <口令>` 参数；
2. `SYNC_TOKEN` 环境变量；
3. `.secrets\sync-token.txt` 的首行。

三处都没有时 `start.ps1 -Lan` 以非零状态退出。准备随机口令文件的推荐方式：

```powershell
New-Item -ItemType Directory -Force .secrets | Out-Null
[System.IO.File]::WriteAllText("$PWD\.secrets\sync-token.txt", [guid]::NewGuid().ToString('N'))
.\sync-server\start.ps1 -Lan
```

脚本通过环境变量把口令交给服务进程，日志只显示“口令已启用”，不打印口令本身。直接运行 `node ... --token <口令>` 时，口令会留在自己的命令行和 shell 历史里，建议改用环境变量或脚本。开放成功时启动日志会明确出现 `已对局域网开放`；看不到就说明仍在回环模式。

如果已有实例在运行，`start.ps1` 只会检查它，不会替用户重启。因此从回环切到局域网时先执行 `stop.ps1` 再 `start.ps1 -Lan`。手动指定的 `-Lan`、`-PublicHost` 只对本次启动有效；需要每次登录都保持局域网模式时，把对应设置写进下文的 `host.config.json`。

### 本机配置：`host.config.json`（可选，不提交）

`start.ps1` 每次启动时读取 `sync-server\host.config.json`。文件不存在时全部取默认值，即只监听回环。它供需要开机自启时也保留参数的情况使用：

```json
{
  "lan": true,
  "publicHost": "192.168.1.5:7788",
  "tokenFile": ".secrets\\sync-token.txt"
}
```

| 键 | 作用 | 省略时 |
| --- | --- | --- |
| `lan` | 等同 `-Lan`：监听 `0.0.0.0`，必须有口令 | 只监听 `127.0.0.1` |
| `publicHost` | 等同 `-PublicHost`：二维码里使用的外部地址 | 由服务端枚举网卡 |
| `tokenFile` | 口令文件，相对仓库根或绝对路径 | `.secrets\sync-token.txt` |

显式给出的 `-Lan`、`-PublicHost` 优先于文件；给出 `-Token` 时也优先于环境变量和口令文件。文件损坏或字段类型不对时，脚本退回默认参数，并把原因写进 `logs\start.log`。`lan` 接受真正的布尔值，也接受 `true`、`yes`、`1` 与 `false`、`no`、`0` 这些字面量（不区分大小写）；其它值会报错并回退。每次读到配置文件时，日志都会记录本次采用的设置。换了网络或 DHCP 地址后，记得同步修改 `publicHost` 里的 IP，否则旧二维码会指向不存在的地址；改完用 `stop.ps1` 加 `start.ps1` 使配置生效。

### 直接运行服务端与参数

前台运行便于观察日志，也适用于不使用 PowerShell 脚本的环境：

```sh
# HTTPS：自签证书
node sync-server/server.mjs --tls-cert sync-server/tls/cert.pem --tls-key sync-server/tls/key.pem

# 指定端口、数据文件，并监听局域网（务必同时配置 TLS 与口令）
node sync-server/server.mjs --port 7788 --data D:\sync\chat.json --host 0.0.0.0 \
  --tls-cert sync-server/tls/cert.pem --tls-key sync-server/tls/key.pem --token <口令>

# 反代、端口映射或域名场景：显式告诉服务端手机该连哪里
node sync-server/server.mjs --host 0.0.0.0 --token <口令> \
  --tls-cert sync-server/tls/cert.pem --tls-key sync-server/tls/key.pem \
  --public-host 192.168.1.5:7788
```

监听非回环地址而没有设置口令时，服务端进程直接拒绝启动。默认只监听回环时，本机自用无需口令。命令行参数、对应环境变量和默认值如下：

| 参数 | 环境变量 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `--port` | `SYNC_PORT` | `7788` | 监听端口 |
| `--host` | `SYNC_HOST` | `127.0.0.1` | 监听地址；局域网设备要连时用 `0.0.0.0`，必须同时给口令 |
| `--public-host` | `SYNC_PUBLIC_HOST` | 空（自动枚举网卡） | 配对码中的对外地址，如 `192.168.1.5:7788`；反代、端口映射、域名等无法自动推断的场景使用 |
| `--data` | `SYNC_DATA` | `sync-server/data/sync-data.json` | 数据文件；相对路径按当前工作目录解析 |
| `--name` | `SYNC_NAME` | 主机名 | 只在服务端日志中显示，不再对外返回 |
| `--token` | `SYNC_TOKEN` | 空（不鉴权） | 访问口令；设置后按[访问控制](#访问控制与凭证)携带，否则 401 |
| `--tls-cert` | `SYNC_TLS_CERT` | 空 | PEM 证书路径；与 `--tls-key` 同时提供才启用 HTTPS |
| `--tls-key` | `SYNC_TLS_KEY` | 空 | PEM 私钥路径 |
| `--allow-origin` | `SYNC_ALLOWED_ORIGINS` | 空 | 额外放行的跨域来源，逗号分隔，可重复提供 |
| `--no-webview-origin` | — | 未提供（= 放行） | 不再放行 Android 外壳的 `https://dsapp.local` 来源 |

服务启动时会打印端口、数据文件路径、跨域白名单与口令状态，不会打印口令值；未设口令时会有醒目提示。`Ctrl+C` 会先落盘再退出。

### 与本机 Web 服务配合

`local-server`（默认端口 7789）在**它自己启动时**查看 `sync-server\tls\cert.pem` 是否存在，据此决定同步上游使用 HTTPS 还是明文 HTTP，也就是是否设置 `SYNC_CA_FILE`；运行期间不会跟着改变。因此：

- 证书生成或更换后，要重启 `local-server`。只重启其中一个可能让上游协议与端口不匹配，`/sync/api/*` 会返回 502。
- 如果 `local-server` 已经在监听（例如 7789 已在运行）而当时没有证书，`sync-server\start.ps1` 会故意跳过自动生成证书，只打印切换步骤，以免把使用 HTTP 的上游指向 TLS 端口。
- 要从明文同步切到 HTTPS：先 `.\local-server\stop.ps1`，再 `node sync-server\gen-cert.mjs`，然后 `.\sync-server\stop.ps1` 与 `.\sync-server\start.ps1`，最后 `.\local-server\start.ps1`。两个服务都重启后便重新对齐。

`local-server` 用 `SYNC_CA_FILE` 或 `SYNC_FINGERPRINT` 校验同步上游的自签证书，具体由它自己的启动脚本或环境提供。浏览器只访问回环上的 `local-server`，不直接接触自签证书。

### Windows 开机自启（可选，需自行布置）

仓库的启动脚本不创建系统启动项，也没有附带生成 `.vbs` 的安装脚本。维护者本机上已有的自启项位于 `%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\deepseek-chat-sync.vbs`：每次登录用无窗口的 Windows PowerShell 5.1 调用一次零参数的 `sync-server\start.ps1`。把它改名为 `.vbs.disabled` 即停用；这次隐藏运行的 stderr 在 `sync-server\logs\autostart.err.log`，启停结果在 `logs\start.log`。在自己机器上布置自启时，也应注意零参数启动只监听回环；要长期开放局域网请使用上一节的 `host.config.json`。

## 接口

表里的“需令牌”指按[访问控制](#访问控制与凭证)的规则处理，不是所有情况下都要令牌。

| 方法 | 路径 | 请求 | 响应 |
| --- | --- | --- | --- |
| GET | `/api/health` | — | `{ ok, format, version, time, tokenRequired, tls, certFingerprint, tlsFingerprint, records, sessions, messages, prompts, settings, tombstones }` |
| GET | `/api/state` | — | `{ ok, format, version, time, records: SyncRecord[] }`，全量，含墓碑 |
| POST | `/api/sync` | `{ device, records }`，可带 `epoch` | `{ ok, applied: { accepted, rejected }, collapsed, records: SyncRecord[] }`，合并后的全量 |
| GET | `/` | — | 协议身份、`certFingerprint`、口令与 TLS 状态、端点清单 |

`/api/health` 不返回主机名与数据文件路径；它的 `format` 为 `chat-demo-sync`，这就是启动脚本等待的健康检查标记。`certFingerprint` 在明文 HTTP 下为 `null`，旧字段名 `tlsFingerprint` 保留同值。组建立后，健康检查还会返回 `groupId`、`groupName`、`hostDeviceId`、`groupEpoch` 与 `groupDevices`。单次请求体上限为 32 MB，超过时按现有错误响应处理。

## 组与配对码

组信息保存在数据文件同目录的 `group.json`。设备令牌只保存 SHA-256 哈希；配对码一次性使用，10 分钟内有效。下面的响应均为 JSON。

| 方法 | 路径 | 请求 | 响应与权限 |
| --- | --- | --- | --- |
| GET | `/api/group` | — | `{ ok, group }`；尚未建组时 `group` 为 `null` |
| POST | `/api/group/create` | `{ device, name, groupName?, canHost? }` | `{ ok, group, deviceToken, invite: { code, expiresAt }, certFingerprint, pair }`；仅尚未建组时可用 |
| POST | `/api/group/join` | `{ code, device, name, canHost? }` | `{ ok, group, deviceToken }`；配对码一次性使用 |
| POST | `/api/group/invite` | 需令牌 | `{ ok, invite: { code, expiresAt }, certFingerprint, pair }`；仅主机可调用 |
| POST | `/api/group/host` | `{ device, targetDeviceId, epoch }`，需令牌 | `{ ok, group }`；`epoch` 不匹配返回 409 |
| POST | `/api/group/revoke` | `{ targetDeviceId }`，需主机令牌 | `{ ok, group }`；不能移除主机自己 |

`POST /api/sync` 可以携带 `epoch`；带旧值会返回 `409 { error: 'epoch_stale', group }`，客户端刷新组信息后重试。建组和邀请是仅有的两条管理入口，因此自签指纹只随它们的配对码返回；`join` 的响应不包含指纹，加入方是在扫码或手动填写时先在客户端完成证书固定，再提交配对码。

> “主机”首先是组内的管理角色：把某台设备指定为主机，不会把数据搬到那台设备上，数据始终由客户端当前连接的同步地址提供。电脑版由运行 `sync-server` 的机器提供数据。手机也能真正提供数据：本仓 APK 已包含原生主机运行时，在应用的 设置 → 设备与同步 →「本机作为主机」里开启「数据主机」即可，默认监听 `8788`。电脑版与手机主机使用同一套记录、合并与配对规则。

### 二维码配对串（`pair`）

`create` 与 `invite` 的响应都带一个 `pair` 对象，供页面绘制二维码：

```json
{
  "pair": {
    "uri": "deepseek-sync://pair?v=1&h=192.168.1.5:7788&c=ABCD2345&f=7a8bc5…ade3&x=1766000000",
    "host": "192.168.1.5:7788",
    "reachable": true,
    "reason": null,
    "candidates": ["192.168.1.5:7788"]
  }
}
```

| 字段 | 说明 |
| --- | --- |
| `uri` | 自描述串：`v` 协议版本（当前 `1`）；`h` 服务地址 `host[:port]`（省略端口即 7788）；`c` 8 位配对码；`f` 证书 SHA-256（64 位小写十六进制，仅 HTTPS）；`x` 到期时刻（Unix 秒） |
| `host` | `uri` 中使用的地址；不可达时为 `null` |
| `reachable` | `false` 表示这张码手机用不了，页面据此显示操作说明而不画码 |
| `reason` | `loopback`（只监听回环）、`no-address`（没找到可用网卡）、`no-tls`（有地址但服务没有 TLS 证书）或 `null` |
| `candidates` | 本机其它可用地址，第一项就是 `uri` 里那个 |

**为什么由服务端拼串：** 电脑上的同步页面由 `local-server` 托管，页面来源永远是回环地址；用 `location.origin` 拼出来的地址会让手机连接手机自己。服务端才知道自己监听在哪里、这台机器有哪些可达网卡，所以页面只负责把 `uri` 画成二维码。

**没有 TLS 证书就不给码（`reason=no-tls`）。** Android 对非回环明文地址直接拒绝，也不允许首次使用即信任自签证书；缺少 `f` 的二维码扫了也连不上。先用 `gen-cert.mjs` 生成证书，再用 HTTPS 重启服务。地址问题（`loopback` / `no-address`）优先于证书问题报告，因为默认部署两样都缺，最先要解决的是开局域网模式。

**地址怎么选。** 显式提供 `--public-host` 就使用它，并视为可达（反代场景）；否则只监听回环时报 `loopback`；监听 `0.0.0.0` 时枚举 IPv4 网卡，排除 internal、`169.254.*`、回环地址以及常见虚拟网卡（VirtualBox、VMware、Hyper-V 的 MAC 前缀），再按 `192.168.*`、`10.*`、`172.16–31.*`、其它的顺序取首选。没有可用地址时报 `no-address`，此时用 `--public-host` 指定。`candidates` 里会列出其他可能可用的地址。

二维码与 `invite.code` 是同一次邀请的两种呈现，服务端只存 `codeHash`。展示端在 `x` 到期时撤图只是界面提示；真正的闸门是 `join` 时对码的哈希比对和有效期检查，码仍是一次性、10 分钟有效。

## 访问控制与凭证

### 跨域来源

来自浏览器的请求会带 `Origin`。服务按这个表决定是否放行：

| 来源 | 判定 |
| --- | --- |
| 没有 `Origin`（curl、本机脚本、同源导航） | 放行 |
| `http://127.0.0.1`、`http://localhost`、`http://[::1]`（端口不限） | 放行，供开发服务器与 `local-server` 使用 |
| 与请求 `Host` 严格同源的明文 HTTP 来源 | 放行，供局域网同一地址访问 |
| `https://dsapp.local`（Android 外壳的虚拟源；`--no-webview-origin` 可关闭） | 放行 |
| `--allow-origin` / `SYNC_ALLOWED_ORIGINS` 中列出的来源 | 放行 |
| 其它公网来源、`Origin: null`（沙箱 iframe / data: / blob:）、端口不同的非回环来源 | 403，且不返回任何 CORS 头 |

预检请求（`OPTIONS`）和真实请求走同一道来源检查，所以 `Content-Type: text/plain` 的跨站简单请求也写不进去。通过检查的 `OPTIONS` 返回 204 和 CORS 头，允许 `GET`、`POST`、`Content-Type`、`Authorization`、`X-Sync-Token`；响应只回显被允许的具体 `Origin`，不使用通配符。

### 主口令与设备令牌

两种凭证都可以放在 `Authorization: Bearer <凭证>` 或 `X-Sync-Token: <凭证>` 请求头里：

- **主口令**是 `--token` / `SYNC_TOKEN` 设置的服务访问口令。它不随请求内容或响应泄露；服务用定长比较，日志不打印口令。客户端直连 7788 时，手动填地址的脚本或命令行需要自己带上它。
- **设备令牌**在入组或建组成功后由服务端发放。此后客户端发请求会带设备令牌；服务端只保存哈希；移除设备后，该设备的旧令牌随即失效。
- **本机反向代理**（`local-server`）会在请求没有 `Authorization` / `X-Sync-Token` 时补上主口令，口令来自 `.secrets\sync-token.txt` 首行，其次 `SYNC_TOKEN`。已带设备令牌的请求不会被覆盖。`local-server` 只在启动时读一次口令，换了口令要重启它。由于浏览器无需知道主口令，走 `http://127.0.0.1:7789/sync/api/*` 的页面可以自动完成局域网模式下的认证。

设置主口令后，`/api/*` 默认都要有效凭证（主口令或任一设备令牌），**例外**是无需凭证的引导路由：查询组 `GET /api/group`、用配对码加入 `POST /api/group/join`，以及尚未建组时的 `POST /api/group/create`。`/api/health` 在设置主口令后也需要凭证；`GET /` 不受影响。未设置主口令但已经建组时，`/api/state`、`/api/sync`、邀请、换主机和移除设备这些组操作要有效设备令牌；健康检查、查询组、加入，以及尚未建组时的首次建组仍然公开。已有组后再次调用建组也需要有效令牌。

## 记录格式

每条同步记录的形状：

```json
{
  "kind": "message",
  "id": "<消息 id>",
  "sessionId": "<所属会话 id>",
  "updatedAt": 1770000000000,
  "device": "dev-a1b2c3d4",
  "deletedAt": null,
  "data": { "id": "...", "role": "assistant", "parentId": "...", "blocks": [] }
}
```

`kind` 共五种，主键是 `kind + ":" + id`：

| `kind` | 内容 | `id` 与范围 |
| --- | --- | --- |
| `session` | 会话级元数据，不含消息 | 会话 id |
| `message` | 完整消息对象 | 消息 id；所属会话记在 `sessionId` |
| `settings` | 整份可同步设置，一条记录装全部 | 固定 `device-agnostic` |
| `prompt` | 系统提示词库中的每一条，`data` 为 `{ id, name, content, createdAt }` | 提示词 id |
| `prompt-selection` | 当前选中的提示词，`data` 为 `{ selectedId }`；`null` 表示内置默认 | 固定 `selected` |

`updatedAt` 是修改时间戳，`device` 只在 `updatedAt` 相同时用于打破平局。`deletedAt` 非空即墓碑，此时 `data` 为 `null`；只有 `session`、`message`、`prompt` 会墓碑化，`settings` 与 `prompt-selection` 是始终存在的整份记录，墓碑按非法记录拒绝。

校验采用白名单：`settings` 的 `data` 只保留十个字段——语言、主题、字号、位置、模型、推理强度、深度思考、智能搜索、侧边栏和同步服务地址。`apiKey`、`syncDeviceId`、`syncDeviceName` 以及与局域网口令相关的键即使被客户端塞进来，也会在落盘前被去掉，所以数据文件中不会出现 API Key 或设备名。设备名是各设备自己的标识，不跨端覆盖；附件原件也不在同步记录中。

## 合并规则

1. `updatedAt` 较大者胜；相同则 `device` 的字符串较大者胜，两端算出的赢家一致。
2. 会话被删除时，它名下的消息一律墓碑化；墓碑字段只由会话墓碑推导，保证各端结果一致。
3. 服务端与客户端必须使用同一套规则。本服务端的 `compareRecords` / `collapseDeletedSessions` 与 `src/services/sync/merge.ts` 逐条对应，修改一侧要同步修改另一侧。

同步只包含上面的五类记录；图片等附件原件不参与同步，只同步文件名、大小、类型等元数据。删除记录会以墓碑形式长期保留以防复活，目前**不自动清理墓碑**；数据量变大时需要人工清理数据文件。服务按记录做合并，不是整库覆盖，所以两端独有的记录都会保留。

## 限制与适用场景

- **面向可信设备与可信网络。** 默认只有回环监听；开放局域网必须设置口令。它不是公网托管服务，也不提供云账号体系。确需跨不可信网络使用时，请在受信任的隧道或 VPN 内传输，并继续保留口令与 TLS。
- **只同步五类记录。** 聊天与消息、可同步设置、提示词及其选中项；不同步附件原件，也不同步 API Key、设备 ID 或设备名。见[记录格式](#记录格式)。
- **单个同步服务进程、单个 JSON 文件。** 适合个人或小范围多端使用，不是多实例集群或高并发写入方案。虽然服务会处理外部修改并合并，仍建议只让一个同步服务写入同一个数据文件。
- **不会自动清理墓碑。** 删除记录一直保留；清理前请备份并确认没有离线设备还持有旧记录，否则已删除内容可能被旧数据带回来。

## 数据文件

```json
{ "format": "chat-demo-sync", "version": 2, "updatedAt": 0, "records": { "session:<id>": { ... } } }
```

写入采用先写 `*.tmp` 再原子重命名的替换方式；`Ctrl+C` 退出前会尝试落盘。进程被强杀时，最多丢掉最后一次尚未落盘的写入（内存改动有 200ms 的延迟写入窗口）。

服务在 `/api/health`、`/api/state`、`POST /api/sync` 处理前会先 `stat` 数据文件（看 `mtimeMs` 与 `size`）；发现文件被别处修改（手工编辑，或另一个实例写入）时会重新读取，按 LWW **并入**内存再答请求，不会整份覆盖内存里刚收到但尚未落盘的记录。读取时若正好撞上原子替换，会有限重试；仍读不到就先用内存视图应答，下个请求再对账。手工修改数据文件仍需保持上面的 JSON 结构；不想承担误改风险时，优先通过客户端或 `/api/sync` 写入。

## 协议版本

当前 `version` 为 **2**。相对 v1 新增 `settings`、`prompt`、`prompt-selection` 三种记录，v1 只有 `session` 与 `message`。混用版本不会静默写坏数据，而是明确报错：

- 旧客户端（v1）连新服务端（v2）：客户端发现服务端版本更大，拒绝同步并提示升级页面。
- 新客户端（v2）连旧服务端（v1）：旧服务端不认新 `kind`，整批推送判为非法并返回 400。

两端一起升级即可。只含 `session` / `message` 的旧数据文件可以被 v2 服务端直接载入，缺失的新类型按 0 条处理。

## 验证与排查

下面的自检用于本地验证，请在仓库根目录运行，并使用不含真实聊天数据的隔离环境；不要对生产数据文件做实验。

### 证书指纹自检（无需手机）

`tools/tls-pin-sim.mjs` 用 Node 复刻 Android 的固定判断：没 pin 拒、错 pin 拒、对 pin 通。它默认访问 `/api/health`，退出码 `0` = 通过、`2` = 没有 pin 被拒、`3` = 指纹不匹配被拒。

这些期望值基于**未设置主口令**的回环 HTTPS 实例。工具只在 HTTP 状态为 200 时返回 0；如果服务设了主口令，`/api/health` 不带凭证会返回 401，工具会以退出码 1 结束。要验证指纹固定本身，请用不设口令的临时实例：

```sh
# 需要先用 HTTPS 启动服务，并把端口和指纹换成实际值
node tools/tls-pin-sim.mjs --url https://127.0.0.1:7788                 # 期望退出码 2
node tools/tls-pin-sim.mjs --url https://127.0.0.1:7788 --pin <64 位指纹>  # 期望 0
node tools/tls-pin-sim.mjs --url https://127.0.0.1:7788 --pin 0000...0000 # 期望 3
```

### 配对与接口诊断

配对串的编解码和二维码矩阵有离线自检，需要先安装前端依赖（在仓库根目录运行 `pnpm install`）：`node tools/pair-qr-sim.mjs`（退出码 0 通过），`node tools/pair-qr-sim.mjs --parse "<配对串>"` 会打印解析出的地址、配对码、指纹和到期时间。下面用 curl 检查服务，假设已经生成 `sync-server/tls/cert.pem` 并以 `--tls-cert` / `--tls-key` 启动为 HTTPS；明文调试时去掉 `--cacert` 并把地址改成 `http://` 和相应端口即可。第 ①、② 条假定未设主口令；第 ③ 条比较设置主口令前后的结果。

```sh
# ① 本机回环来源（未设主口令）：200，并回显 Access-Control-Allow-Origin
curl --cacert sync-server/tls/cert.pem -s -D - -o /dev/null \
  -H "Origin: http://127.0.0.1:7789" https://127.0.0.1:7788/api/health

# ② 陌生来源：403，不返回 Access-Control-Allow-Origin
curl --cacert sync-server/tls/cert.pem -s -D - -o /dev/null \
  -H "Origin: https://evil.example" https://127.0.0.1:7788/api/health

# ③ 设了口令后：不带凭证 401；带对口令 200
curl --cacert sync-server/tls/cert.pem -s -o /dev/null -w "%{http_code}\n" \
  https://127.0.0.1:7788/api/health
curl --cacert sync-server/tls/cert.pem -s -o /dev/null -w "%{http_code}\n" \
  -H "Authorization: Bearer <口令>" https://127.0.0.1:7788/api/health
```

设了主口令后，`/api/health` 不带凭证得到 401 是预期行为。不带 `Origin` 的 curl 本身通过来源检查，只受口令／设备令牌规则约束。手机端连接失败时，依次确认：服务监听地址与端口、手机和电脑在同一可达网络、地址为 HTTPS、手机已保存当前证书指纹（或扫码带入）、以及当时是否要求主口令或仍持有效设备令牌。
