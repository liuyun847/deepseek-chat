#requires -Version 7
<#
.SYNOPSIS
    在桌面 JVM 上验证「手机当数据主机」的自签证书与 TLS 骨架（阶段 1 的验收 a）。

.DESCRIPTION
    为什么需要这个脚本
    ==================
    证书是在设备上生成的，而 Android 里没有 openssl、也没有方便的二进制调试手段：
    DER 编错一位，设备上只会表现为一句「TLS 握手失败」，看不出错在哪。所以这里用
    **同一份源码**（android\java\ds\app\host\*.java）在电脑上先跑一遍，
    用真 openssl 与真 curl 逐项验：

      1. javac --release 8 编译（与 APK 同源码；桌面 JDK 直接编译，不需要 android.jar）
      2. 生成证书 -> openssl x509 -text：看 v3 / SAN / 有效期 / basicConstraints / keyUsage
      3. openssl 自己算 DER 的 SHA-256，与 Java 侧算出的指纹逐字节比对（最要紧的一条）
      4. openssl pkey -check 验私钥；再比证书与私钥的公钥模数是否一致
      5. 再跑一次（不加 --force）：证书从磁盘读回，指纹必须不变（CREATED=false）
      6. 真起一个 HTTPS 服务，curl -k 打 /api/health：状态码 / 字段 / 指纹；另测 404 与 405
      7. openssl s_client 抓服务端真实下发的证书，再算一次指纹（证明 TLS 层喂出去的就是它）
      8. 服务自己收尾退出后，确认端口已释放

    判定全在 PowerShell 里；Java 侧（tools\host-cert-cli）只负责干活并按 KEY=VALUE 输出。

    依赖：.devtools\jdk17（tools\setup-toolchain.ps1 装）、openssl（默认取 Git for Windows
    自带的那份）、Windows 10+ 自带的 curl.exe。缺任何一个都直接报错，不静默跳过。

.PARAMETER Port
    服务自检用的端口（默认 18788）。刻意避开 8788（手机默认）与 7788（桌面同步服务）。

.PARAMETER ServeMs
    服务存活时长（毫秒，默认 6000）。脚本会在它自然退出后再验端口释放。

.EXAMPLE
    .\tools\host-cert-check.ps1

.NOTES
    本脚本不碰任何服务端数据，也不改仓库里的任何文件：中间产物都落在 tmp\hostcert-check\。
#>

param(
    [int]$Port = 18788,
    [int]$ServeMs = 6000
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$OutputEncoding = [Console]::OutputEncoding = [System.Text.Encoding]::UTF8

# 本文件是 UTF-8 with BOM（含中文，Windows PowerShell 5.1 也认）。改动后必须保持 BOM。

$Root = Split-Path -Parent $PSScriptRoot
$Jdk = Join-Path $env:USERPROFILE '.devtools\jdk17'
$Javac = Join-Path $Jdk 'bin\javac.exe'
$Java = Join-Path $Jdk 'bin\java.exe'
$Work = Join-Path $Root 'tmp\hostcert-check'
$Classes = Join-Path $Work 'classes'
$TlsDir = Join-Path $Work 'tls'
$CertPath = Join-Path $TlsDir 'cert.pem'
$KeyPath = Join-Path $TlsDir 'key.pem'

# ── 定位依赖 ────────────────────────────────────────────────────────────────
foreach ($f in @($Javac, $Java)) {
    if (-not (Test-Path -LiteralPath $f)) {
        throw ('缺少 JDK：' + $f + [Environment]::NewLine + '先运行 tools\setup-toolchain.ps1')
    }
}

$pf = [Environment]::GetEnvironmentVariable('ProgramFiles')
$pf86 = [Environment]::GetEnvironmentVariable('ProgramFiles(x86)')
$OpenSsl = $null
foreach ($candidate in @(
    (Join-Path $pf 'Git\usr\bin\openssl.exe'),
    (Join-Path $pf 'Git\mingw64\bin\openssl.exe'),
    (Join-Path $pf86 'Git\usr\bin\openssl.exe'),
    (Join-Path $pf 'OpenSSL-Win64\bin\openssl.exe')
)) {
    if ($candidate -and (Test-Path -LiteralPath $candidate)) { $OpenSsl = $candidate; break }
}
if (-not $OpenSsl) {
    $found = Get-Command openssl -ErrorAction SilentlyContinue
    if ($found) { $OpenSsl = $found.Source }
}
if (-not $OpenSsl) {
    throw '找不到 openssl（装 Git for Windows 即可，它自带一份）'
}

$Curl = (Get-Command curl.exe -ErrorAction SilentlyContinue).Source
if (-not $Curl) { throw '找不到 curl.exe（Windows 10 1803+ 自带）' }

# ── 判定辅助 ────────────────────────────────────────────────────────────────
$pass = 0
$fail = 0
function Ok($msg) { $script:pass++; Write-Host "  [OK] $msg" -ForegroundColor Green }
function Bad($msg) { $script:fail++; Write-Host "  [!!] $msg" -ForegroundColor Red }
function Test-Ok($cond, $msg) { if ($cond) { Ok $msg } else { Bad $msg } }

Write-Host ''
Write-Host '校验自签证书与 TLS 骨架（源码：android\java\ds\app\host）' -ForegroundColor Cyan
Write-Host "  jdk      $Jdk" -ForegroundColor DarkGray
Write-Host "  openssl  $OpenSsl" -ForegroundColor DarkGray
Write-Host "  curl     $Curl" -ForegroundColor DarkGray

# ── 1. 编译（与 APK 同源码，桌面 JDK）──────────────────────────────────────
Write-Host ''
Write-Host '【1】javac --release 8 编译证书生成器' -ForegroundColor Yellow
if (Test-Path -LiteralPath $Work) { Remove-Item -LiteralPath $Work -Recurse -Force }
New-Item -ItemType Directory -Force -Path $Classes | Out-Null

# 源文件按目录枚举而不是写死：阶段 2 往 host\ 里加了 Json/PairTarget/HostGroup/SyncRecords/SyncStore，
# 以后再加类也不用改本脚本（与 build-apk.ps1 同一取向）。
$sources = @(Get-ChildItem (Join-Path $Root 'android\java\ds\app\host') -Filter *.java |
    ForEach-Object { $_.FullName }) +
    @((Join-Path $Root 'tools\host-cert-cli\dstools\HostCertCli.java'))
foreach ($s in $sources) { if (-not (Test-Path -LiteralPath $s)) { throw ('缺少源文件：' + $s) } }
& $Javac --release 8 -encoding UTF-8 -Xlint:all -d $Classes @sources
Test-Ok ($LASTEXITCODE -eq 0) ('编译通过（--release 8，' + $sources.Count + ' 个源文件）')
if ($LASTEXITCODE -ne 0) { throw 'javac 失败，后面都没意义' }

# ── 2. 生成证书 ────────────────────────────────────────────────────────────
Write-Host ''
Write-Host '【2】生成自签证书（Java 侧，无 openssl 参与）' -ForegroundColor Yellow
$env:JAVA_HOME = $Jdk
$out = @(& $Java -cp $Classes dstools.HostCertCli --dir $TlsDir --force 2>&1)
foreach ($line in $out) { Write-Host "      $line" -ForegroundColor DarkGray }

$info = @{}
foreach ($line in $out) {
    $text = "$line"
    $eq = $text.IndexOf('=')
    if ($eq -gt 0) {
        $key = $text.Substring(0, $eq).Trim()
        $value = $text.Substring($eq + 1).Trim()
        if ($key -match '^[A-Z0-9_]+$') { $info[$key] = $value }
    }
}
foreach ($need in @('CERT_DER_SHA256', 'CERT_PATH', 'KEY_PATH', 'CERT_SAN', 'CERT_NOT_AFTER', 'KEY_MATCH')) {
    if (-not $info.ContainsKey($need)) { throw ('Java 侧没有输出 ' + $need + '，生成流程失败') }
}

$javaFingerprint = $info['CERT_DER_SHA256']
Test-Ok ($javaFingerprint -match '^[0-9a-f]{64}$') ('Java 侧指纹格式正确（' + $javaFingerprint + '）')
Test-Ok ($info['KEY_MATCH'] -eq 'true') '私钥与证书配对（用私钥签名、用证书公钥验签通过）'

if (-not (Test-Path -LiteralPath $CertPath)) { throw ('证书没落盘：' + $CertPath) }
if (-not (Test-Path -LiteralPath $KeyPath)) { throw ('私钥没落盘：' + $KeyPath) }

# ── 3. openssl 解析证书 ────────────────────────────────────────────────────
Write-Host ''
Write-Host '【3】openssl x509 -text 解析（DER 对不对，只有它能判）' -ForegroundColor Yellow
$text = (& $OpenSsl x509 -in $CertPath -noout -text 2>&1) -join [Environment]::NewLine
Write-Host $text -ForegroundColor DarkGray

Test-Ok ($text -match 'Version:\s*3\s*\(0x2\)') 'X.509 v3'
Test-Ok ($text -match 'Signature Algorithm:\s*sha256WithRSAEncryption') '签名算法 sha256WithRSAEncryption'
Test-Ok ($text -match 'Subject:.*CN\s*=\s*deepseek-chat-host') 'Subject CN=deepseek-chat-host'
Test-Ok ($text -match 'Issuer:.*CN\s*=\s*deepseek-chat-host') '自签（Issuer 与 Subject 相同）'
Test-Ok ($text -match 'Public-Key:\s*\(2048 bit\)') 'RSA 2048'
Test-Ok ($text -match 'X509v3 Basic Constraints:\s*critical') 'basicConstraints 是 critical 扩展'
Test-Ok ($text -match '(?m)^\s*CA:TRUE\s*$') 'basicConstraints = CA:TRUE（与电脑版 openssl req -x509 一致）'
Test-Ok ($text -match 'X509v3 Key Usage:\s*critical') 'keyUsage 是 critical 扩展'
Test-Ok ($text -match 'Digital Signature' -and $text -match 'Key Encipherment') 'keyUsage 含 digitalSignature + keyEncipherment'
Test-Ok ($text -match 'X509v3 Subject Key Identifier') '有 Subject Key Identifier'
Test-Ok ($text -match 'X509v3 Authority Key Identifier') '有 Authority Key Identifier'

# SAN：既要是「预期的形状」，也要与本机实际 IP 一致（手机连局域网靠这一条）
$sanText = ((& $OpenSsl x509 -in $CertPath -noout -ext subjectAltName 2>&1) -join ' ') -replace '\s+', ' '
$sanText = $sanText.Trim()
Write-Host "      SAN（openssl）：$sanText" -ForegroundColor DarkGray
Test-Ok ($sanText -match 'DNS:localhost') 'SAN 含 DNS:localhost'
Test-Ok ($sanText -match 'IP Address:127\.0\.0\.1') 'SAN 含 IP 127.0.0.1'

# 每个本机 IPv4 都必须出现在 SAN 里（证书是给局域网用的，漏一个就有一台电脑连不上）
$localIps = @()
try {
    $localIps = @(Get-NetIPAddress -AddressFamily IPv4 -ErrorAction Stop |
        Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' } |
        ForEach-Object { $_.IPAddress })
} catch {
    Write-Host '      （Get-NetIPAddress 不可用，跳过本机 IP 覆盖检查）' -ForegroundColor DarkYellow
}
$missingIps = @($localIps | Where-Object { $sanText -notmatch ('IP Address:' + [regex]::Escape($_)) })
Test-Ok ($missingIps.Count -eq 0) ("SAN 覆盖本机全部 IPv4（本机 $($localIps.Count) 个；缺 $($missingIps.Count) 个）")

# 有效期：本机时钟下必须还有效，且至少还能用 9 年（默认 3650 天）
$checkend = (& $OpenSsl x509 -in $CertPath -noout -checkend (9 * 365 * 24 * 3600) 2>&1) -join ' '
Test-Ok ($checkend -match 'will not expire') ('有效期至少还剩 9 年（到期 ' + $info['CERT_NOT_AFTER'] + '）')

# ── 4. 指纹：openssl 与 Java 必须逐字节一致 ────────────────────────────────
Write-Host ''
Write-Host '【4】指纹对拍（openssl -fingerprint -sha256 vs Java）' -ForegroundColor Yellow
$opensslFingerprint = ((& $OpenSsl x509 -in $CertPath -noout -fingerprint -sha256 2>&1) -join ' ') -replace '.*=\s*', ''
$opensslFingerprint = ($opensslFingerprint -replace '[^0-9a-fA-F]', '').ToLower()
Write-Host "      openssl $opensslFingerprint" -ForegroundColor DarkGray
Write-Host "      java    $javaFingerprint" -ForegroundColor DarkGray
Test-Ok ($opensslFingerprint -eq $javaFingerprint) '指纹一致（64 位小写十六进制，无分隔符）'

# ── 5. 私钥 ────────────────────────────────────────────────────────────────
Write-Host ''
Write-Host '【5】私钥检查' -ForegroundColor Yellow
$keyCheck = ((& $OpenSsl pkey -in $KeyPath -noout -check 2>&1) -join ' ').Trim()
Test-Ok ($keyCheck -match 'is valid') ('私钥可用（openssl pkey -check：' + $keyCheck + '）')
$certModulus = ((& $OpenSsl x509 -in $CertPath -noout -modulus 2>&1) -join '')
$keyModulus = ((& $OpenSsl rsa -in $KeyPath -noout -modulus 2>&1) -join '')
Test-Ok ($certModulus -eq $keyModulus -and $certModulus) '证书与私钥的公钥模数一致'

# ── 6. 再跑一次：证书从磁盘读回，指纹必须不变 ──────────────────────────────
Write-Host ''
Write-Host '【6】重读已有证书（不加 --force）' -ForegroundColor Yellow
$out2 = @(& $Java -cp $Classes dstools.HostCertCli --dir $TlsDir 2>&1)
$info2 = @{}
foreach ($line in $out2) {
    $text2 = "$line"
    $eq = $text2.IndexOf('=')
    if ($eq -gt 0) {
        $key = $text2.Substring(0, $eq).Trim()
        if ($key -match '^[A-Z0-9_]+$') { $info2[$key] = $text2.Substring($eq + 1).Trim() }
    }
}
Test-Ok ($info2['CREATED'] -eq 'false') '第二次运行没有重新生成（复用磁盘上的证书）'
Test-Ok ($info2['CERT_DER_SHA256'] -eq $javaFingerprint) '读回来的指纹与原证书一致（重启沿用同一张证书）'
Test-Ok ($info2['CERT_SAN'] -match 'IP:127\.0\.0\.1') '读回来的证书能解析出 SAN（状态展示依赖它）'

# ── 7. 真起一个 HTTPS 服务 ─────────────────────────────────────────────────
Write-Host ''
Write-Host '【7】HTTPS 服务自检（curl -k + openssl s_client）' -ForegroundColor Yellow
$serveLog = Join-Path $Work 'serve.log'
$serveArgs = @('-cp', $Classes, 'dstools.HostCertCli', '--dir', $TlsDir, '--serve', "$Port", '--serve-ms', "$ServeMs")
$proc = Start-Process -FilePath $Java -ArgumentList $serveArgs -PassThru -WindowStyle Hidden -RedirectStandardOutput $serveLog -RedirectStandardError (Join-Path $Work 'serve.err.log')

$healthPath = Join-Path $Work 'health.json'
$code = '000'
for ($i = 0; $i -lt 40; $i++) {
    Start-Sleep -Milliseconds 250
    $code = (& $Curl -sS -k --max-time 2 -o $healthPath -w '%{http_code}' "https://127.0.0.1:$Port/api/health" 2>$null)
    if ($code -eq '200') { break }
}
$health = if (Test-Path -LiteralPath $healthPath) { Get-Content -Raw -LiteralPath $healthPath } else { '' }
Write-Host "      GET /api/health -> $code" -ForegroundColor DarkGray
Write-Host "      $($health.Trim())" -ForegroundColor DarkGray

Test-Ok ($code -eq '200') 'GET /api/health 返回 200（自签证书被 -k 接受，握手成功）'
Test-Ok ($health -match '"ok":true') 'health 里 ok=true'
Test-Ok ($health -match '"format":"chat-demo-sync"') 'health 里 format=chat-demo-sync（与电脑版同标识）'
Test-Ok ($health -match '"version":2') 'health 里 version=2（协议版本，与电脑版同数字）'
Test-Ok ($health -match '"tls":true') 'health 里 tls=true'
Test-Ok ($health -match '"tokenRequired":false') 'health 里 tokenRequired=false（没设主口令）'
Test-Ok ($health -match '"records":0') 'health 里带记录计数（空库 records=0）'
Test-Ok ($health -match '"version"') 'health 里带 version'
Test-Ok ($health -match ('"certFingerprint":"' + [regex]::Escape($javaFingerprint) + '"')) 'health 里的指纹与证书一致'

# 阶段 2 起 /api/state 已可用；本工具起的主机绑 0.0.0.0（与手机一致）= 严格模式，
# 所以除 /api/health 之外的 /api/* 一律要先过设备令牌闸（未认证连 404 都拿不到，不暴露端点清单）
$stateCode = (& $Curl -sS -k --max-time 3 -o (Join-Path $Work 'state.json') -w '%{http_code}' "https://127.0.0.1:$Port/api/state" 2>$null)
$stateBody = if (Test-Path -LiteralPath (Join-Path $Work 'state.json')) { Get-Content -Raw -LiteralPath (Join-Path $Work 'state.json') } else { '' }
Test-Ok ($stateCode -eq '401') "严格模式下无令牌 GET /api/state 返回 401（实际 $stateCode）"
Test-Ok ($stateBody -match '需要访问凭证') '401 的文案与电脑版一致（需要访问凭证）'
Test-Ok ($stateBody -notmatch 'records') '401 的响应里不含任何记录内容（未认证读不到数据）'

# 未知方法/端点：health 免令牌，所以走得到路由判定，回 404 且 error 与电脑版同文案（阶段 1 是 405，阶段 2 对齐电脑版）
$postCode = (& $Curl -sS -k --max-time 3 -X POST -o (Join-Path $Work 'post.json') -w '%{http_code}' "https://127.0.0.1:$Port/api/health" 2>$null)
$postBody = if (Test-Path -LiteralPath (Join-Path $Work 'post.json')) { Get-Content -Raw -LiteralPath (Join-Path $Work 'post.json') } else { '' }
Test-Ok ($postCode -eq '404') "未知方法返回 404（阶段 2 起与电脑版对齐，阶段 1 是 405；实际 $postCode）"
Test-Ok ($postBody -match '未知端点: POST /api/health') '未知方法的 error 文案与电脑版一致'
$nopeCode = (& $Curl -sS -k --max-time 3 -o NUL -w '%{http_code}' "https://127.0.0.1:$Port/api/nope" 2>$null)
Test-Ok ($nopeCode -eq '401') "严格模式下未认证的未知 /api 路径也是 401（不暴露端点清单；实际 $nopeCode）"

# s_client：验证 TLS 层真的把这张证书发出来了（而不是 curl 用了别的什么）
$sclient = ('' | & $OpenSsl s_client -connect "127.0.0.1:$Port" -servername localhost 2>&1) -join [Environment]::NewLine
$servedPem = [regex]::Match($sclient, '(?s)-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----').Value
Test-Ok ($servedPem -ne '') 'openssl s_client 拿到了服务端下发的证书'
if ($servedPem) {
    $servedPath = Join-Path $Work 'served.pem'
    [System.IO.File]::WriteAllText($servedPath, $servedPem + [Environment]::NewLine)
    $servedFingerprint = ((& $OpenSsl x509 -in $servedPath -noout -fingerprint -sha256 2>&1) -join ' ') -replace '.*=\s*', ''
    $servedFingerprint = ($servedFingerprint -replace '[^0-9a-fA-F]', '').ToLower()
    Test-Ok ($servedFingerprint -eq $javaFingerprint) "服务端下发的证书指纹与生成的一致（$servedFingerprint）"
}

# ── 8. 服务收尾、端口释放 ──────────────────────────────────────────────────
Write-Host ''
Write-Host '【8】停止与端口释放' -ForegroundColor Yellow
$exited = $proc.WaitForExit($ServeMs + 8000)
if (-not $exited) {
    Bad ('服务没有在预期时间内自行退出，强制结束（检查 ' + $serveLog + '）')
    Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
    Start-Sleep -Milliseconds 500
} else {
    Ok ('服务自行退出（退出码 ' + $proc.ExitCode + '）')
}
if ($exited) { Test-Ok ($proc.ExitCode -eq 0) '退出码为 0（stop() 走的是正常路径）' }

$afterCode = (& $Curl -sS -k --max-time 2 -o NUL -w '%{http_code}' "https://127.0.0.1:$Port/api/health" 2>$null)
Test-Ok ($afterCode -ne '200') "停止后端口不再响应（curl 得到 $afterCode）"

$listening = @(Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)
Test-Ok ($listening.Count -eq 0) "端口 $Port 已释放（监听条目 $($listening.Count) 个）"

$serveDone = if (Test-Path -LiteralPath $serveLog) { Get-Content -Raw -LiteralPath $serveLog } else { '' }
$doneMatch = [regex]::Match($serveDone, 'SERVE_DONE=(\d+)')
Test-Ok ($doneMatch.Success) ('服务端自己统计到已处理请求：SERVE_DONE=' + $doneMatch.Groups[1].Value)

# ── 汇总 ────────────────────────────────────────────────────────────────────
Write-Host ''
Write-Host ('-' * 46)
Write-Host "证书目录（可手动复看）：$TlsDir" -ForegroundColor DarkGray
if ($fail -eq 0) {
    Write-Host "全部通过（$pass 项）" -ForegroundColor Green
    Write-Host '手机上无法这样验证，所以这一步是阶段 1 证书/TLS 的唯一硬证据。' -ForegroundColor DarkGray
} else {
    Write-Host "通过 $pass　失败 $fail" -ForegroundColor Red
    exit 1
}
