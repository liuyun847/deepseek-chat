#requires -Version 7
<#
.SYNOPSIS
    手机端（Java）与电脑版（Node sync-server）逐字段对拍：协议是否真的一致。

.DESCRIPTION
    为什么需要这个脚本
    ==================
    阶段 2 的验收核心是「手机端响应与电脑版 sync-server 逐字段一致」。手机上既起不了电脑版，
    也没法逐字段 diff，所以这里用**同一份** android\java\ds\app\host\*.java 在桌面 JVM 上把
    主机真起起来（真 TLS、真 HTTP、真数据文件），再让两端跑同一串请求：

      A 端（电脑版）：node sync-server/server.mjs   （HTTPS，同样给一份临时证书）
      B 端（手机端）：java dstools.HostSyncCli      （同一份手机源码，桌面 JVM 编译）

    请求序列按「状态推进」编排：空库 -> 建组 -> 入组 -> 新增/更新/时间相等/墓碑 ->
    epoch 冲突 -> 各种 400/401/403/409 -> health 计数。每步两端都发一次，然后

      1. 把「每次运行必然不同」的字段归一化（时间戳、随机令牌/码/组 id、证书指纹、配对串）
      2. 剩下的部分做递归深比较（对象按键、数组按元素、标量按类型 + 值）
      3. 逐步骤打一行对照表；有差异就把差异路径全列出来

    另外三组断言（与电脑版无关，只判手机端该有的行为）：
      【3】格式与相对关系：令牌/组 id/配对码的形状、invite TTL 约 10 分钟、
           指纹与本端证书文件一致、group.json 里只有 hash 没有明文令牌
      【4】严格鉴权（手机监听 0.0.0.0）：局域网来源没令牌一律 401，本机回环可信
      【5】主口令模式（0.0.0.0 + 主口令）：tokenRequired=true，带主口令能建组/读数据

    判定全在 PowerShell 里；Java 侧（tools\host-sync-cli）只负责把主机起起来并按 KEY=VALUE 输出。

    依赖：.devtools\jdk17、node 18+、openssl（Git for Windows 自带）、curl.exe（Windows 自带）。

.PARAMETER NodePort
    电脑版监听端口（默认 18790）。刻意避开 8788（手机默认）、7788（正式同步服务）、
    18788（host-cert-check.ps1 用）。

.PARAMETER JavaPort
    手机端（桌面 JVM）监听端口（默认 18791）。

.PARAMETER CleanWork
    收尾时删掉 tmp\host-sync-check\（默认保留，便于手动复看结果与落盘文件）。

.PARAMETER ShowBodies
    把每个响应的完整 JSON 打出来（默认只打对照表与差异）。

.EXAMPLE
    .\tools\host-sync-check.ps1

.NOTES
    本脚本只读仓库里的源码，不碰任何服务端数据：中间产物都落在 tmp\host-sync-check\。
#>

param(
    [int]$NodePort = 18790,
    [int]$JavaPort = 18791,
    [int]$StrictPort = 18792,
    [int]$MasterPort = 18793,
    [switch]$CleanWork,
    [switch]$ShowBodies
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$OutputEncoding = [Console]::OutputEncoding = [System.Text.Encoding]::UTF8

# 本文件是 UTF-8 with BOM（含中文，Windows PowerShell 5.1 也认）。改动后必须保持 BOM。

$Root = Split-Path -Parent $PSScriptRoot
$Jdk = Join-Path $env:USERPROFILE '.devtools\jdk17'
$Javac = Join-Path $Jdk 'bin\javac.exe'
$Java = Join-Path $Jdk 'bin\java.exe'
$Work = Join-Path $Root 'tmp\host-sync-check'
$Classes = Join-Path $Work 'classes'
$NodeDir = Join-Path $Work 'node'
$JavaDir = Join-Path $Work 'java'

# ── 定位依赖 ────────────────────────────────────────────────────────────────
foreach ($f in @($Javac, $Java)) {
    if (-not (Test-Path -LiteralPath $f)) {
        throw ('缺少 JDK：' + $f + [Environment]::NewLine + '先运行 tools\setup-toolchain.ps1')
    }
}
$NodeExe = (Get-Command node -ErrorAction SilentlyContinue).Source
if (-not $NodeExe) { throw '找不到 node（需要 18+：对拍的另一端就是电脑版 sync-server）' }

$pf = [Environment]::GetEnvironmentVariable('ProgramFiles')
$pf86 = [Environment]::GetEnvironmentVariable('ProgramFiles(x86)')
$OpenSsl = $null
foreach ($candidate in @(
    (Join-Path $pf 'Git\usr\bin\openssl.exe'),
    (Join-Path $pf 'Git\mingw64\bin\openssl.exe'),
    (Join-Path $pf86 'Git\usr\bin\openssl.exe')
)) {
    if ($candidate -and (Test-Path -LiteralPath $candidate)) { $OpenSsl = $candidate; break }
}
if (-not $OpenSsl) { throw '找不到 openssl（装 Git for Windows 即可，它自带一份）' }
$Curl = (Get-Command curl.exe -ErrorAction SilentlyContinue).Source
if (-not $Curl) { throw '找不到 curl.exe（Windows 10 1803+ 自带）' }

# ── 判定辅助 ────────────────────────────────────────────────────────────────
$script:pass = 0
$script:fail = 0
function Ok($msg) { $script:pass++; Write-Host "  [OK] $msg" -ForegroundColor Green }
function Bad($msg) { $script:fail++; Write-Host "  [!!] $msg" -ForegroundColor Red }
function Test-Ok($cond, $msg) { if ($cond) { Ok $msg } else { Bad $msg } }

function Step($n, $msg) {
    Write-Host ''
    Write-Host "[$n] $msg" -ForegroundColor Yellow
}

# ── 准备目录 ────────────────────────────────────────────────────────────────
if (Test-Path -LiteralPath $Work) {
    # 只删自己这一层的产物；端口/进程检查在下面单独做
    Get-ChildItem -LiteralPath $Work -Force | Remove-Item -Recurse -Force
} else {
    New-Item -ItemType Directory -Force -Path $Work | Out-Null
}
foreach ($d in @($Classes, $NodeDir, $JavaDir)) {
    New-Item -ItemType Directory -Force -Path $d | Out-Null
}

Write-Host ''
Write-Host '手机端 vs 电脑版：协议逐字段对拍' -ForegroundColor Cyan
Write-Host "  node     $NodeExe" -ForegroundColor DarkGray
Write-Host "  java     $Java" -ForegroundColor DarkGray
Write-Host "  openssl  $OpenSsl" -ForegroundColor DarkGray
Write-Host "  curl     $Curl" -ForegroundColor DarkGray
Write-Host "  端口     电脑版 $NodePort / 手机端 $JavaPort / 严格模式 $StrictPort / 主口令 $MasterPort" -ForegroundColor DarkGray

# ── 1. 编译（与 APK 同一份源码；桌面 JDK，不带 android.jar）──────────────────
Step 1 'javac --release 8 编译手机端主机源码（与 APK 同源）'
$sources = @(Get-ChildItem (Join-Path $Root 'android\java\ds\app\host') -Filter *.java |
    ForEach-Object { $_.FullName }) +
    @((Join-Path $Root 'tools\host-sync-cli\dstools\HostSyncCli.java'))
foreach ($s in $sources) { if (-not (Test-Path -LiteralPath $s)) { throw ('缺少源文件：' + $s) } }
& $Javac --release 8 -encoding UTF-8 -Xlint:all -d $Classes @sources
Test-Ok ($LASTEXITCODE -eq 0) ('编译通过（--release 8，' + $sources.Count + ' 个源文件）')
if ($LASTEXITCODE -ne 0) { throw 'javac 失败，后面都没意义' }

# ── 2. 进程与 HTTP 小工具 ───────────────────────────────────────────────────
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)

function Test-PortFree([int]$Port, [string]$Label) {
    $busy = @(Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)
    if ($busy.Count -gt 0) {
        throw ("端口 $Port 已被占用（$Label 要用），先停掉占用进程：" +
            ($busy | ForEach-Object { 'pid=' + $_.OwningProcess } | Select-Object -First 3) -join ', ')
    }
}

function New-ServerProcess([string]$File, [string[]]$Arguments, [string]$WorkDir) {
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $File
    foreach ($a in $Arguments) { $psi.ArgumentList.Add($a) }
    $psi.WorkingDirectory = $WorkDir
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
    $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8
    $psi.UseShellExecute = $false
    return [System.Diagnostics.Process]::Start($psi)
}

function Invoke-Curl {
    param(
        [string]$Url,
        [string]$Method = 'GET',
        [string]$BodyPath = '',
        [string[]]$Headers = @(),
        [string]$Tag = 'x'
    )
    $bodyOut = Join-Path $Work ("resp-" + $Tag + ".json")
    $headOut = Join-Path $Work ("resp-" + $Tag + ".head")
    if (Test-Path -LiteralPath $bodyOut) { Remove-Item -LiteralPath $bodyOut -Force }
    $argv = @('-sS', '-k', '--max-time', '90', '-o', $bodyOut, '-D', $headOut, '-w', '%{http_code}')
    if ($Method -ne 'GET') { $argv += @('-X', $Method) }
    foreach ($h in $Headers) { $argv += @('-H', $h) }
    if ($BodyPath) { $argv += @('--data-binary', ('@' + $BodyPath), '-H', 'Content-Type: application/json') }
    $argv += $Url
    $statusText = (& $Curl @argv 2>&1) -join ' '
    # %{http_code} 只在成功时落在 stdout；curl 报错时 stdout 可能为空、错误里还有 "127.0.0.1"，
    # 所以必须整串严格匹配三位数，否则「连不上」会被误读成状态码 127
    $status = 0
    if ($statusText.Trim() -match '^(\d{3})$') { $status = [int]$Matches[1] }
    $body = ''
    if (Test-Path -LiteralPath $bodyOut) { $body = Get-Content -Raw -LiteralPath $bodyOut }
    $headText = ''
    if (Test-Path -LiteralPath $headOut) { $headText = Get-Content -Raw -LiteralPath $headOut }
    return [pscustomobject]@{ Status = $status; Body = $body; Headers = $headText; StatusRaw = $statusText }
}

function ConvertTo-JsonValue([string]$Text) {
    if ([string]::IsNullOrWhiteSpace($Text)) { return $null }
    $trim = $Text.Trim()
    if ($trim -eq '[]') { return [pscustomobject]@{ EmptyArray = $true } }
    try { return ($trim | ConvertFrom-Json -AsHashtable) } catch { return $null }
}

function Wait-Health([string]$Base, [int]$Tries = 80) {
    for ($i = 0; $i -lt $Tries; $i++) {
        $probe = Invoke-Curl -Url ($Base + '/api/health') -Tag 'probe'
        if ($probe.Status -eq 200) { return $true }
        Start-Sleep -Milliseconds 250
    }
    return $false
}

# ── 3. JSON 取值与形状小工具（对拍断言共用）───────────────────────────────
function Get-Prop($Object, [string]$Name) {
    if ($Object -is [System.Collections.IDictionary]) { return $Object[$Name] }
    return $null
}
function Test-Shape($Value, [string]$Pattern) {
    return ($Value -is [string]) -and ($Value -match $Pattern)
}
function Get-JavaJson([string]$StepId) { return $script:stepResults[$StepId]['java'].Json }
function Get-NodeJson([string]$StepId) { return $script:stepResults[$StepId]['node'].Json }
function Get-Record($Body, [string]$Kind, [string]$Id) {
    if (-not ($Body['records'] -is [System.Collections.IList])) { return $null }
    foreach ($r in $Body['records']) {
        if ($r['kind'] -eq $Kind -and $r['id'] -eq $Id) { return $r }
    }
    return $null
}

# ── 3. 归一化 + 深比较 ──────────────────────────────────────────────────────
# 每次运行必然不同的字段（差异清单里逐条列了）：按「路径」替换成占位符，
# 这样两端的结构与非易变字段仍然逐字段比对。
$script:VolatilePaths = @{
    'time'                       = '<time>'
    'certFingerprint'            = '<fp>'
    'tlsFingerprint'             = '<fp>'
    'groupId'                    = '<group>'
    'group.groupId'              = '<group>'
    'deviceToken'                = '<token>'
    'group.createdAt'            = '<ts>'
    'group.devices.joinedAt'     = '<ts>'
    'group.devices.lastSeenAt'   = '<ts>'
    'invite.code'                = '<code>'
    'invite.expiresAt'           = '<ts>'
    'pair.uri'                   = '<uri>'
    'pair.host'                  = '<pairaddr>'
    'pair.candidates'            = '<pairaddr>'
}

function Get-Normalized {
    param($Value, [string]$Path = '')
    if ($null -eq $Value) { return $null }
    if ($Value -is [System.Collections.IDictionary]) {
        $out = [ordered]@{}
        foreach ($key in @($Value.Keys)) {
            $childPath = if ($Path) { $Path + '.' + $key } else { [string]$key }
            if ($script:VolatilePaths.ContainsKey($childPath)) {
                $out[$key] = $script:VolatilePaths[$childPath]
                continue
            }
            $out[$key] = Get-Normalized -Value $Value[$key] -Path $childPath
        }
        return $out
    }
    if ($Value -is [System.Collections.IList]) {
        $list = New-Object System.Collections.ArrayList
        foreach ($item in $Value) { [void]$list.Add((Get-Normalized -Value $item -Path $Path)) }
        return , $list.ToArray()
    }
    if ($Path -eq 'pair.host' -or $Path -eq 'pair.candidates') {
        return ($Value -replace ':\d+', ':<port>')
    }
    return $Value
}

function Format-Scalar($Value) {
    if ($null -eq $Value) { return 'null' }
    if ($Value -is [string]) { return ('"' + $Value + '"') }
    return [string]$Value
}

function Compare-JsonDeep {
    param($Left, $Right, [string]$Path, $Diffs, [ref]$Leaves)
    $leftDict = $Left -is [System.Collections.IDictionary]
    $rightDict = $Right -is [System.Collections.IDictionary]
    if ($leftDict -or $rightDict) {
        if (-not ($leftDict -and $rightDict)) {
            [void]$Diffs.Add(('{0}: 类型不同（{1} vs {2}）' -f $Path, (Format-Scalar $Left), (Format-Scalar $Right)))
            return
        }
        $leftKeys = @($Left.Keys)
        $rightKeys = @($Right.Keys)
        foreach ($key in $leftKeys) {
            $childPath = $Path + '.' + $key
            if (-not $Right.Contains($key)) {
                [void]$Diffs.Add(('{0}: 电脑版没有这个键（手机端 = {1}）' -f $childPath, (Format-Scalar $Left[$key])))
                continue
            }
            Compare-JsonDeep -Left $Left[$key] -Right $Right[$key] -Path $childPath -Diffs $Diffs -Leaves $Leaves
        }
        foreach ($key in $rightKeys) {
            if (-not $Left.Contains($key)) {
                [void]$Diffs.Add(('{0}: 手机端没有这个键（电脑版 = {1}）' -f ($Path + '.' + $key), (Format-Scalar $Right[$key])))
            }
        }
        return
    }
    $leftList = $Left -is [System.Collections.IList]
    $rightList = $Right -is [System.Collections.IList]
    if ($leftList -or $rightList) {
        if (-not ($leftList -and $rightList)) {
            [void]$Diffs.Add(('{0}: 类型不同（{1} vs {2}）' -f $Path, (Format-Scalar $Left), (Format-Scalar $Right)))
            return
        }
        if ($Left.Count -ne $Right.Count) {
            [void]$Diffs.Add(('{0}: 数组长度不同（{1} vs {2}）' -f $Path, $Left.Count, $Right.Count))
        }
        $shared = [Math]::Min($Left.Count, $Right.Count)
        for ($i = 0; $i -lt $shared; $i++) {
            Compare-JsonDeep -Left $Left[$i] -Right $Right[$i] -Path ('{0}[{1}]' -f $Path, $i) -Diffs $Diffs -Leaves $Leaves
        }
        return
    }
    $Leaves.Value = $Leaves.Value + 1
    $leftNum = ($Left -is [int] -or $Left -is [long] -or $Left -is [double] -or $Left -is [decimal] -or $Left -is [int16] -or $Left -is [single])
    $rightNum = ($Right -is [int] -or $Right -is [long] -or $Right -is [double] -or $Right -is [decimal] -or $Right -is [int16] -or $Right -is [single])
    if ($leftNum -and $rightNum) {
        if ([double]$Left -ne [double]$Right) {
            [void]$Diffs.Add(('{0}: 值不同（{1} vs {2}）' -f $Path, (Format-Scalar $Left), (Format-Scalar $Right)))
        }
        return
    }
    if ($null -eq $Left -and $null -eq $Right) { return }
    if ($null -eq $Left -or $null -eq $Right) {
        [void]$Diffs.Add(('{0}: 一侧为 null（{1} vs {2}）' -f $Path, (Format-Scalar $Left), (Format-Scalar $Right)))
        return
    }
    if ($Left.GetType() -ne $Right.GetType()) {
        [void]$Diffs.Add(('{0}: 类型不同（{1} vs {2}）' -f $Path, $Left.GetType().Name, $Right.GetType().Name))
        return
    }
    if ($Left -is [string]) {
        if (-not $Left.Equals($Right, [System.StringComparison]::Ordinal)) {
            [void]$Diffs.Add(('{0}: 值不同（"{1}" vs "{2}"）' -f $Path, $Left, $Right))
        }
        return
    }
    if ($Left -ne $Right) {
        [void]$Diffs.Add(('{0}: 值不同（{1} vs {2}）' -f $Path, (Format-Scalar $Left), (Format-Scalar $Right)))
    }
}

# ── 4. 请求序列（两端逐步同发；Auth 用各自上下文里的令牌）──────────────────
Step 2 '起两端：电脑版 sync-server（Node） vs 手机端主机（Java，同一份源码）'

$ctxNode = @{ Base = 'https://127.0.0.1:' + $NodePort; PhoneToken = ''; PcToken = ''; InviteCode = '' }
$ctxJava = @{ Base = 'https://127.0.0.1:' + $JavaPort; PhoneToken = ''; PcToken = ''; InviteCode = '' }
$contexts = @{ node = $ctxNode; java = $ctxJava }

function Expand-Template([string]$Text, $Ctx) {
    $out = $Text
    $out = $out.Replace('{{PHONE_TOKEN}}', [string]$Ctx.PhoneToken)
    $out = $out.Replace('{{PC_TOKEN}}', [string]$Ctx.PcToken)
    $out = $out.Replace('{{INVITE_CODE}}', [string]$Ctx.InviteCode)
    return $out
}

# 会话 / 消息 / 设置 / 提示词：一次编好，后面按需重复引用
$BodySession = @'
{"device":"phone-1","records":[{"kind":"session","id":"s1","updatedAt":1000,"device":"phone-1","data":{"id":"s1","title":"第一个会话","createdAt":900,"updatedAt":900}}]}
'@
$BodyMessage = @'
{"device":"phone-1","records":[{"kind":"message","id":"m1","sessionId":"s1","updatedAt":1100,"device":"phone-1","data":{"id":"m1","role":"user","content":"你好，世界","createdAt":1000}}]}
'@
$BodyOlder = @'
{"device":"phone-1","records":[{"kind":"session","id":"s1","updatedAt":900,"device":"phone-1","data":{"id":"s1","title":"更旧的标题","createdAt":900,"updatedAt":900}}]}
'@
$BodyTieWin = @'
{"device":"phone-1","records":[{"kind":"session","id":"s1","updatedAt":1000,"device":"zeta","data":{"id":"s1","title":"时间相等，device=zeta 胜","createdAt":900,"updatedAt":900}}]}
'@
$BodyTieLose = @'
{"device":"phone-1","records":[{"kind":"session","id":"s1","updatedAt":1000,"device":"phone-0","data":{"id":"s1","title":"时间相等，device=phone-0 输","createdAt":900,"updatedAt":900}}]}
'@
$BodySessionTomb = @'
{"device":"phone-1","records":[{"kind":"session","id":"s1","updatedAt":2000,"device":"phone-1","deletedAt":2000,"data":null}]}
'@
$BodySettings = @'
{"device":"phone-1","records":[{"kind":"settings","id":"device-agnostic","updatedAt":1200,"device":"phone-1","data":{"locale":"zh-CN","themePreference":"dark","model":"deepseek-chat","reasoningEffort":"low","thinking":true,"search":false,"siderCollapsed":false,"syncServerUrl":"https://example.local/sync","location":{"region":"江苏省","city":"南京市"}}}]}
'@
$BodyPrompt = @'
{"device":"phone-1","records":[{"kind":"prompt","id":"p1","updatedAt":1300,"device":"phone-1","data":{"id":"p1","name":"翻译","content":"把下面的内容翻成英文","createdAt":1200}},{"kind":"prompt-selection","id":"selected","updatedAt":1300,"device":"phone-1","data":{"selectedId":"p1"}}]}
'@
$BodySettingsTomb = @'
{"device":"phone-1","records":[{"kind":"settings","id":"device-agnostic","updatedAt":1400,"device":"phone-1","deletedAt":1400,"data":null}]}
'@
$BodyPromptTomb = @'
{"device":"phone-1","records":[{"kind":"prompt","id":"p1","updatedAt":1600,"device":"phone-1","deletedAt":1600,"data":null}]}
'@
$BodySettingsExtra = @'
{"device":"phone-1","records":[{"kind":"settings","id":"device-agnostic","updatedAt":1500,"device":"phone-1","data":{"locale":"en-US","themePreference":"light","fontScale":"large","model":"deepseek-reasoner","reasoningEffort":"max","thinking":false,"search":true,"siderCollapsed":true,"syncServerUrl":"https://example.local/sync","apiKey":"sk-不该出现","syncDeviceName":"不该出现","location":null}}]}
'@
$BodyBadFormat = @'
{"format":"other-sync","device":"phone-1","records":[]}
'@
$BodyBadKind = @'
{"device":"phone-1","records":[{"kind":"nope","id":"x","updatedAt":1,"device":"phone-1","data":{}}]}
'@
$BodyBadRecords = @'
{"device":"phone-1","records":{}}
'@
$BodyBadJson = '{oops'
$BodyDeviceMismatch = @'
{"device":"someone-else","records":[]}
'@
$BodyInvite = '{}{}'
$BodyJoin = @'
{"code":"{{INVITE_CODE}}","device":"pc-1","name":"台式机","canHost":true}
'@
$BodyJoinAgain = @'
{"code":"{{INVITE_CODE}}","device":"pc-1","name":"台式机","canHost":true}
'@
$BodyHostPc = @'
{"targetDeviceId":"pc-1","epoch":1}
'@
$BodyHostStale = @'
{"targetDeviceId":"phone-1","epoch":1}
'@
$BodyHostBack = @'
{"targetDeviceId":"phone-1","epoch":2}
'@
$BodyRevokeGhost = @'
{"targetDeviceId":"ghost"}
'@
$BodyEpochStale = @'
{"device":"phone-1","epoch":2,"records":[]}
'@
$BodyEpochCurrent = @'
{"device":"phone-1","epoch":3,"records":[]}
'@
$BodyEpochString = @'
{"device":"phone-1","epoch":"3","records":[]}
'@

$steps = @(
    [pscustomobject]@{ Id = 'S01'; Name = '协议身份';               Method = 'GET';    Path = '/';                  Auth = 'none';  Body = $null;             Expect = 200 },
    [pscustomobject]@{ Id = 'S02'; Name = '空库探活';               Method = 'GET';    Path = '/api/health';        Auth = 'none';  Body = $null;             Expect = 200 },
    [pscustomobject]@{ Id = 'S03'; Name = '空库全量';               Method = 'GET';    Path = '/api/state';         Auth = 'none';  Body = $null;             Expect = 200 },
    [pscustomobject]@{ Id = 'S04'; Name = '未建组的组信息';         Method = 'GET';    Path = '/api/group';         Auth = 'none';  Body = $null;             Expect = 200 },
    [pscustomobject]@{ Id = 'S05'; Name = '未知端点';               Method = 'GET';    Path = '/api/nope';          Auth = 'none';  Body = $null;             Expect = 404 },
    [pscustomobject]@{ Id = 'S06'; Name = '未知方法';               Method = 'POST';   Path = '/api/health';        Auth = 'none';  Body = $BodyInvite;       Expect = 404 },
    [pscustomobject]@{ Id = 'S07'; Name = '建组';                   Method = 'POST';   Path = '/api/group/create';  Auth = 'none';  Body = '{"device":"phone-1","name":"雷电9","groupName":"我的设备"}'; Expect = 200; Capture = 'create' },
    [pscustomobject]@{ Id = 'S08'; Name = '重复建组（带令牌）';     Method = 'POST';   Path = '/api/group/create';  Auth = 'phone'; Body = '{"device":"other"}'; Expect = 409 },
    [pscustomobject]@{ Id = 'S09'; Name = '无令牌读全量';           Method = 'GET';    Path = '/api/state';         Auth = 'none';  Body = $null;             Expect = 401 },
    [pscustomobject]@{ Id = 'S10'; Name = '错令牌读全量';           Method = 'GET';    Path = '/api/state';         Auth = 'wrong'; Body = $null;             Expect = 401 },
    [pscustomobject]@{ Id = 'S11'; Name = '正确令牌读全量';         Method = 'GET';    Path = '/api/state';         Auth = 'phone'; Body = $null;             Expect = 200 },
    [pscustomobject]@{ Id = 'S12'; Name = 'LWW：新增会话';          Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodySession;      Expect = 200 },
    [pscustomobject]@{ Id = 'S13'; Name = 'LWW：新增消息';          Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodyMessage;      Expect = 200 },
    [pscustomobject]@{ Id = 'S14'; Name = 'LWW：更旧版本被拒';      Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodyOlder;        Expect = 200 },
    [pscustomobject]@{ Id = 'S15'; Name = 'LWW：时间相等 device 大胜'; Method = 'POST'; Path = '/api/sync';          Auth = 'phone'; Body = $BodyTieWin;       Expect = 200 },
    [pscustomobject]@{ Id = 'S16'; Name = 'LWW：时间相等 device 小负'; Method = 'POST'; Path = '/api/sync';          Auth = 'phone'; Body = $BodyTieLose;      Expect = 200 },
    [pscustomobject]@{ Id = 'S17'; Name = '墓碑：会话删除连带消息';  Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodySessionTomb;  Expect = 200 },
    [pscustomobject]@{ Id = 'S18'; Name = '墓碑后的全量';           Method = 'GET';    Path = '/api/state';         Auth = 'phone'; Body = $null;             Expect = 200 },
    [pscustomobject]@{ Id = 'S19'; Name = '设置整份推送';           Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodySettings;     Expect = 200 },
    [pscustomobject]@{ Id = 'S20'; Name = '提示词+选中项';          Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodyPrompt;       Expect = 200 },
    [pscustomobject]@{ Id = 'S21'; Name = '设置墓碑非法';           Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodySettingsTomb; Expect = 400 },
    [pscustomobject]@{ Id = 'S22'; Name = '提示词墓碑';             Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodyPromptTomb;   Expect = 200 },
    [pscustomobject]@{ Id = 'S23'; Name = '设置白名单+补 fontScale'; Method = 'POST';  Path = '/api/sync';          Auth = 'phone'; Body = $BodySettingsExtra; Expect = 200 },
    [pscustomobject]@{ Id = 'S24'; Name = '协议不匹配';             Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodyBadFormat;    Expect = 400 },
    [pscustomobject]@{ Id = 'S25'; Name = '未知 kind';              Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodyBadKind;      Expect = 400 },
    [pscustomobject]@{ Id = 'S26'; Name = 'records 不是数组';       Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodyBadRecords;   Expect = 400 },
    [pscustomobject]@{ Id = 'S27'; Name = '坏 JSON';                Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodyBadJson;      Expect = 400; ErrorTextVolatile = $true },
    [pscustomobject]@{ Id = 'S28'; Name = '空请求体';               Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = '';                Expect = 400; ErrorTextVolatile = $true },
    [pscustomobject]@{ Id = 'S29'; Name = 'device 与令牌不一致';    Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodyDeviceMismatch; Expect = 403 },
    [pscustomobject]@{ Id = 'S30'; Name = '生成配对码';             Method = 'POST';   Path = '/api/group/invite';  Auth = 'phone'; Body = $BodyInvite;       Expect = 200; Capture = 'invite' },
    [pscustomobject]@{ Id = 'S31'; Name = '用配对码加入';           Method = 'POST';   Path = '/api/group/join';    Auth = 'none';  Body = $BodyJoin;         Expect = 200; Capture = 'join' },
    [pscustomobject]@{ Id = 'S32'; Name = '配对码一次性';           Method = 'POST';   Path = '/api/group/join';    Auth = 'none';  Body = $BodyJoinAgain;    Expect = 403 },
    [pscustomobject]@{ Id = 'S33'; Name = '非主机生成配对码';       Method = 'POST';   Path = '/api/group/invite';  Auth = 'pc';    Body = $BodyInvite;       Expect = 403 },
    [pscustomobject]@{ Id = 'S34'; Name = '换主机（epoch 1）';      Method = 'POST';   Path = '/api/group/host';    Auth = 'pc';    Body = $BodyHostPc;       Expect = 200 },
    [pscustomobject]@{ Id = 'S35'; Name = '换主机 epoch 过期';      Method = 'POST';   Path = '/api/group/host';    Auth = 'pc';    Body = $BodyHostStale;    Expect = 409 },
    [pscustomobject]@{ Id = 'S36'; Name = '换回原主机（epoch 2）';  Method = 'POST';   Path = '/api/group/host';    Auth = 'pc';    Body = $BodyHostBack;     Expect = 200 },
    [pscustomobject]@{ Id = 'S37'; Name = '非主机移除设备';         Method = 'POST';   Path = '/api/group/revoke';  Auth = 'pc';    Body = '{"targetDeviceId":"phone-1"}'; Expect = 403 },
    [pscustomobject]@{ Id = 'S38'; Name = '主机移除自己';           Method = 'POST';   Path = '/api/group/revoke';  Auth = 'phone'; Body = '{"targetDeviceId":"phone-1"}'; Expect = 409 },
    [pscustomobject]@{ Id = 'S39'; Name = '移除不在组的设备';       Method = 'POST';   Path = '/api/group/revoke';  Auth = 'phone'; Body = $BodyRevokeGhost;   Expect = 404 },
    [pscustomobject]@{ Id = 'S40'; Name = '推送 epoch 过期';        Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodyEpochStale;   Expect = 409 },
    [pscustomobject]@{ Id = 'S41'; Name = '推送当前 epoch';         Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodyEpochCurrent; Expect = 200 },
    [pscustomobject]@{ Id = 'S42'; Name = 'epoch 非整数不参与判定'; Method = 'POST';   Path = '/api/sync';          Auth = 'phone'; Body = $BodyEpochString;  Expect = 200 },
    [pscustomobject]@{ Id = 'S43'; Name = '收尾探活（计数）';       Method = 'GET';    Path = '/api/health';        Auth = 'phone'; Body = $null;             Expect = 200 },
    [pscustomobject]@{ Id = 'S44'; Name = 'Origin 白名单';          Method = 'GET';    Path = '/api/health';        Auth = 'none';  Body = $null;             Expect = 200; Origin = 'https://dsapp.local' },
    [pscustomobject]@{ Id = 'S45'; Name = 'Origin 非白名单';        Method = 'GET';    Path = '/api/health';        Auth = 'none';  Body = $null;             Expect = 403; Origin = 'https://evil.example' },
    [pscustomobject]@{ Id = 'S46'; Name = '预检 OPTIONS';           Method = 'OPTIONS';Path = '/api/sync';          Auth = 'none';  Body = $null;             Expect = 204 },
    [pscustomobject]@{ Id = 'S47'; Name = '组信息（有组）';         Method = 'GET';    Path = '/api/group';         Auth = 'phone'; Body = $null;             Expect = 200 }
)

# ── 5. 起两端 ───────────────────────────────────────────────────────────────
Test-PortFree $NodePort '电脑版'
Test-PortFree $JavaPort '手机端'

# 电脑版要一份临时证书（仓库里 sync-server\tls\ 的正式证书不动）
& $OpenSsl req -x509 -newkey rsa:2048 -nodes -days 1 -subj '/CN=deepseek-chat-host' -keyout (Join-Path $NodeDir 'key.pem') -out (Join-Path $NodeDir 'cert.pem') 2>&1 | Out-Null
Test-Ok ($LASTEXITCODE -eq 0 -and (Test-Path (Join-Path $NodeDir 'cert.pem'))) '电脑版临时证书已生成（openssl，1 天有效）'

$nodeProc = $null
$javaProc = $null
$nodeOut = ''
$javaOut = ''

try {
    $nodeProc = New-ServerProcess -File $NodeExe -Arguments @(
        'sync-server/server.mjs',
        '--port', "$NodePort",
        '--host', '127.0.0.1',
        '--data', (Join-Path $NodeDir 'sync-data.json'),
        '--tls-cert', (Join-Path $NodeDir 'cert.pem'),
        '--tls-key', (Join-Path $NodeDir 'key.pem')
    ) -WorkDir $Root
    $nodeDrain = $nodeProc.StandardOutput.ReadToEndAsync()
    $nodeErr = $nodeProc.StandardError.ReadToEndAsync()

    $javaProc = New-ServerProcess -File $Java -Arguments @(
        '-cp', $Classes,
        'dstools.HostSyncCli',
        '--dir', $JavaDir,
        '--port', "$JavaPort",
        '--bind', '127.0.0.1'
    ) -WorkDir $Root
    $readyLine = ''
    for ($i = 0; $i -lt 200; $i++) {
        $line = $javaProc.StandardOutput.ReadLine()
        if ($null -eq $line) { break }
        if ($line -like 'SERVE_READY=*') { $readyLine = $line; break }
    }
    Test-Ok ($readyLine -ne '') ('手机端主机已启动（' + $readyLine + '）')

    $nodeOk = Wait-Health $ctxNode.Base
    $javaOk = Wait-Health $ctxJava.Base
    Test-Ok $nodeOk ('电脑版就绪（' + $ctxNode.Base + '）')
    Test-Ok $javaOk ('手机端就绪（' + $ctxJava.Base + '）')
    if (-not ($nodeOk -and $javaOk)) { throw '两端没都起来，后面的对拍没有意义' }

    function Get-CertFingerprint([string]$CertPath) {
        $text = ((& $OpenSsl x509 -in $CertPath -noout -fingerprint -sha256 2>&1) -join ' ') -replace '.*=\s*', ''
        return (($text -replace '[^0-9a-fA-F]', '')).ToLower()
    }
    $script:nodeCertFp = Get-CertFingerprint (Join-Path $NodeDir 'cert.pem')
    $script:javaCertFp = Get-CertFingerprint (Join-Path $JavaDir 'cert.pem')

    # ── 3. 逐步骤对拍 ──────────────────────────────────────────────────────
    Step 3 '同一串请求打两端，逐字段 diff'
    Write-Host ('    {0,-5}{1,-30}{2,-26}{3,-10}{4,5}{5,7}  {6}' -f '步骤', '场景', '请求', '状态码', '字段', '差异', '结论')
    Write-Host ('    ' + ('-' * 104))

    $script:stepResults = @{}
    $script:totalLeaves = 0
    $script:tableRows = New-Object System.Collections.ArrayList
    $script:diffDetails = New-Object System.Collections.ArrayList

    foreach ($step in $steps) {
        $results = @{}
        foreach ($side in @('node', 'java')) {
            $ctx = $contexts[$side]
            $headers = @()
            switch ($step.Auth) {
                'phone' { if ($ctx.PhoneToken) { $headers += ('Authorization: Bearer ' + $ctx.PhoneToken) } }
                'pc'    { if ($ctx.PcToken) { $headers += ('Authorization: Bearer ' + $ctx.PcToken) } }
                'wrong' { $headers += 'Authorization: Bearer wrong-token' }
                default { }
            }
            if ($step.Origin) { $headers += ('Origin: ' + $step.Origin) }

            $bodyPath = ''
            if ($step.BigBody) {
                $bodyPath = Join-Path $Work ('body-big-' + $side + '.json')
                $pad = '{"device":"phone-1","records":[],"pad":"' + ('a' * (33 * 1024 * 1024)) + '"}'
                [System.IO.File]::WriteAllText($bodyPath, $pad, $Utf8NoBom)
            } elseif ($null -ne $step.Body) {
                $text = Expand-Template $step.Body $ctx
                $bodyPath = Join-Path $Work ('body-' + $side + '-' + $step.Id + '.json')
                [System.IO.File]::WriteAllText($bodyPath, $text, $Utf8NoBom)
            }

            $res = Invoke-Curl -Url ($ctx.Base + $step.Path) -Method $step.Method -BodyPath $bodyPath -Headers $headers -Tag ($side + '-' + $step.Id)
            $json = ConvertTo-JsonValue $res.Body
            $res | Add-Member -NotePropertyName 'Json' -NotePropertyValue $json -Force
            $results[$side] = $res

            if ($step.Capture -and ($json -is [System.Collections.IDictionary])) {
                switch ($step.Capture) {
                    'create' { $ctx.PhoneToken = [string]$json['deviceToken'] }
                    'invite' { if ($json['invite'] -is [System.Collections.IDictionary]) { $ctx.InviteCode = [string]$json['invite']['code'] } }
                    'join'   { $ctx.PcToken = [string]$json['deviceToken'] }
                }
            }
        }
        $script:stepResults[$step.Id] = $results

        $statusOk = ($results['node'].Status -eq $step.Expect) -and ($results['java'].Status -eq $step.Expect)
        if ($step.ErrorTextVolatile) {
            foreach ($side in @('node', 'java')) {
                if ($results[$side].Json -is [System.Collections.IDictionary]) {
                    $results[$side].Json['error'] = '<error-text>'
                }
            }
        }
        $diffs = New-Object System.Collections.ArrayList
        $leafBox = 0
        $nodeNorm = Get-Normalized -Value $results['node'].Json -Path ''
        $javaNorm = Get-Normalized -Value $results['java'].Json -Path ''
        $leafRef = [ref]$leafBox
        Compare-JsonDeep -Left $nodeNorm -Right $javaNorm -Path '$' -Diffs $diffs -Leaves $leafRef
        $script:totalLeaves += $leafBox

        $statusPairs = ('{0}/{1}' -f $results['node'].Status, $results['java'].Status)
        $verdict = 'FAIL'
        if ($statusOk -and $diffs.Count -eq 0) { $verdict = 'OK' }
        $color = 'Gray'
        if ($verdict -ne 'OK') { $color = 'Red' }
        $row = '{0,-5}{1,-30}{2,-26}{3,-10}{4,5}{5,7}  {6}' -f $step.Id, $step.Name, ($step.Method + ' ' + $step.Path), $statusPairs, $leafBox, $diffs.Count, $verdict
        Write-Host ('    ' + $row) -ForegroundColor $color
        [void]$script:tableRows.Add([pscustomobject]@{
                Id = $step.Id; Name = $step.Name; Request = ($step.Method + ' ' + $step.Path)
                Status = $statusPairs; Leaves = $leafBox; Diffs = $diffs.Count; Ok = ($verdict -eq 'OK')
            })

        $label = ('{0} {1}（{2}）' -f $step.Id, $step.Name, ($step.Method + ' ' + $step.Path))
        if ($statusOk) {
            Ok ('状态码符合预期 ' + $step.Expect + '：' + $label)
        } else {
            Bad ('状态码不符预期 ' + $step.Expect + '：' + $label + ' → 电脑版 ' + $results['node'].Status + ' / 手机端 ' + $results['java'].Status)
        }
        if ($diffs.Count -eq 0) {
            Ok ('逐字段一致（比对 ' + $leafBox + ' 个字段）：' + $label)
        } else {
            Bad ('逐字段不一致（' + $diffs.Count + ' 处）：' + $label)
            foreach ($d in $diffs) {
                Write-Host ('        ' + $d) -ForegroundColor Red
                [void]$script:diffDetails.Add($label + ' :: ' + $d)
            }
        }
        if ($ShowBodies) {
            Write-Host ('      电脑版: ' + $results['node'].Body) -ForegroundColor DarkGray
            Write-Host ('      手机端: ' + $results['java'].Body) -ForegroundColor DarkGray
        }
    }
    Write-Host ''
    Write-Host ('    共比对 ' + $script:totalLeaves + ' 个叶子字段，' + $script:tableRows.Count + ' 个请求场景') -ForegroundColor Cyan

    # ── 4. 请求体边界：1MB 正常、超过 32MB 明确 413 ────────────────────────────
    Step 4 '请求体边界：1MB 能过、Content-Length 超过 32MB 明确 413'
    $big1mb = Join-Path $Work 'body-big-1mb.json'
    $payload1mb = '{"device":"phone-1","records":[{"kind":"message","id":"m-big","sessionId":"s1","updatedAt":2500,"device":"phone-1","data":{"id":"m-big","role":"assistant","content":"' + ('x' * (1024 * 1024)) + '"}}]}'
    [System.IO.File]::WriteAllText($big1mb, $payload1mb, $Utf8NoBom)
    $bigResults = @{}
    foreach ($side in @('node', 'java')) {
        $bigCtx = $contexts[$side]
        $bigRes = Invoke-Curl -Url ($bigCtx.Base + '/api/sync') -Method 'POST' -BodyPath $big1mb -Headers @(('Authorization: Bearer ' + $bigCtx.PhoneToken)) -Tag ('big1mb-' + $side)
        $bigRes | Add-Member -NotePropertyName 'Json' -NotePropertyValue (ConvertTo-JsonValue $bigRes.Body) -Force
        $bigResults[$side] = $bigRes
    }
    Test-Ok (($bigResults['node'].Status -eq 200) -and ($bigResults['java'].Status -eq 200)) ('1MB 请求体两端都 200（' + $bigResults['node'].Status + '/' + $bigResults['java'].Status + '）')
    $bigAppliedNode = Get-Prop $bigResults['node'].Json 'applied'
    $bigAppliedJava = Get-Prop $bigResults['java'].Json 'applied'
    Test-Ok ((Get-Prop $bigAppliedJava 'accepted') -eq (Get-Prop $bigAppliedNode 'accepted')) ('1MB 推送的采纳条数两端一致（accepted=' + (Get-Prop $bigAppliedJava 'accepted') + '）')
    Test-Ok ((Get-Prop $bigResults['java'].Json 'collapsed') -eq (Get-Prop $bigResults['node'].Json 'collapsed')) ('1MB 推送的连带墓碑数两端一致（collapsed=' + (Get-Prop $bigResults['java'].Json 'collapsed') + '）')
    $bigDiffs = New-Object System.Collections.ArrayList
    $bigLeaves = 0
    $bigRef = [ref]$bigLeaves
    $bigNodeNorm = Get-Normalized -Value $bigResults['node'].Json -Path ''
    $bigJavaNorm = Get-Normalized -Value $bigResults['java'].Json -Path ''
    Compare-JsonDeep -Left $bigNodeNorm -Right $bigJavaNorm -Path 'root' -Diffs $bigDiffs -Leaves $bigRef
    Test-Ok ($bigDiffs.Count -eq 0) ('1MB 推送的响应逐字段一致（比对 ' + $bigLeaves + ' 个字段，差异 ' + $bigDiffs.Count + ' 处）')
    foreach ($bigDiff in $bigDiffs) { Write-Host ('        ' + $bigDiff) -ForegroundColor Red }

    $over = Join-Path $Work 'body-big-40mb.json'
    $overPayload = '{"device":"phone-1","records":[],"pad":"' + ('a' * (40 * 1024 * 1024)) + '"}'
    [System.IO.File]::WriteAllText($over, $overPayload, $Utf8NoBom)
    $javaOver = Invoke-Curl -Url ($ctxJava.Base + '/api/sync') -Method 'POST' -BodyPath $over -Headers @(('Authorization: Bearer ' + $ctxJava.PhoneToken)) -Tag 'over-java'
    Test-Ok ($javaOver.Status -eq 413) ('对 Content-Length 超过 32MB 直接 413（实际 ' + $javaOver.Status + '，不会先把 40MB 收进内存）')
    Test-Ok ($javaOver.Body -match '请求体过大') '413 的文案与电脑版同名（请求体过大）'
    $nodeOver = Invoke-Curl -Url ($ctxNode.Base + '/api/sync') -Method 'POST' -BodyPath $over -Headers @(('Authorization: Bearer ' + $ctxNode.PhoneToken)) -Tag 'over-node'
    Write-Host ('      电脑版对同一请求：curl 看到状态 ' + $nodeOver.Status + ' —— 它先回 100-continue、收满 32MB 才断开，客户端可能读不到 413（已知差异 D8）') -ForegroundColor DarkGray
}
finally {
    # 收尾：电脑版直接结束；手机端关 stdin 让它走正常退出路径（顺带验证 stop() 不炸）
    if ($javaProc -and -not $javaProc.HasExited) {
        try { $javaProc.StandardInput.Close() } catch { }
        if (-not $javaProc.WaitForExit(8000)) { Stop-Process -Id $javaProc.Id -Force -ErrorAction SilentlyContinue }
        try { $javaOut = $javaProc.StandardOutput.ReadToEnd() } catch { }
    }
    if ($nodeProc -and -not $nodeProc.HasExited) {
        Stop-Process -Id $nodeProc.Id -Force -ErrorAction SilentlyContinue
        Start-Sleep -Milliseconds 300
    }
    [System.IO.File]::WriteAllText((Join-Path $Work 'node-stdout.log'), [string]$nodeOut, $Utf8NoBom)
    [System.IO.File]::WriteAllText((Join-Path $Work 'java-stdout.log'), [string]$javaOut, $Utf8NoBom)
}
 
# ── 7. 语义断言（形状、相对关系、只存 hash）─────────────────────────────────
Step 5 '语义断言：随机值的形状、TTL、指纹、令牌只存 hash'


$javaCreate = Get-JavaJson 'S07'
$nodeCreate = Get-NodeJson 'S07'
$javaJoin = Get-JavaJson 'S31'
$javaInviteBlock = Get-Prop $javaCreate 'invite'
$javaGroupBlock = Get-Prop $javaCreate 'group'

Test-Ok (Test-Shape (Get-Prop $javaCreate 'deviceToken') '^[A-Za-z0-9_-]{32}$') ('设备令牌是 32 字符 base64url（' + (Get-Prop $javaCreate 'deviceToken') + '）')
Test-Ok (Test-Shape (Get-Prop $javaInviteBlock 'code') '^[A-HJ-NP-Z2-9]{8}$') ('配对码是 8 位且去掉了易混字符（' + (Get-Prop $javaInviteBlock 'code') + '）')
Test-Ok (Test-Shape (Get-Prop $javaGroupBlock 'groupId') '^grp-[0-9a-f]{8}$') ('组 id 形如 grp-xxxxxxxx（' + (Get-Prop $javaGroupBlock 'groupId') + '）')
Test-Ok (Test-Shape (Get-Prop $javaJoin 'deviceToken') '^[A-Za-z0-9_-]{32}$') '加入后签发的设备令牌形状正确（与建组时不同）'
Test-Ok ((Get-Prop $javaJoin 'deviceToken') -ne (Get-Prop $javaCreate 'deviceToken')) '每台设备各自一份令牌（互不相同）'

$ttlNode = [double](Get-Prop (Get-Prop $nodeCreate 'invite') 'expiresAt') - [double](Get-Prop (Get-Prop $nodeCreate 'group') 'createdAt')
$ttlJava = [double](Get-Prop $javaInviteBlock 'expiresAt') - [double](Get-Prop $javaGroupBlock 'createdAt')
Test-Ok ([Math]::Abs($ttlNode - 600000) -lt 5000) ('电脑版配对码 TTL ≈ 10 分钟（实测 ' + $ttlNode + ' ms）')
Test-Ok ([Math]::Abs($ttlJava - 600000) -lt 5000) ('手机端配对码 TTL ≈ 10 分钟（实测 ' + $ttlJava + ' ms）')

Test-Ok ((Get-Prop $javaCreate 'certFingerprint') -eq $script:javaCertFp) '手机端 create 的指纹与本机证书文件一致'
Test-Ok ((Get-Prop $nodeCreate 'certFingerprint') -eq $script:nodeCertFp) '电脑版 create 的指纹与本机证书文件一致'
$javaHealth = Get-JavaJson 'S43'
Test-Ok ((Get-Prop $javaHealth 'certFingerprint') -eq $script:javaCertFp) '手机端 health 的指纹与本机证书一致（阶段 1 的指纹口径没变）'
Test-Ok ((Test-Shape (Get-Prop $javaHealth 'certFingerprint') '^[0-9a-f]{64}$')) '指纹仍是 64 位小写十六进制、无分隔符'

$pairJava = Get-Prop $javaCreate 'pair'
Test-Ok (((Get-Prop $pairJava 'reachable') -eq $false) -and ((Get-Prop $pairJava 'reason') -eq 'loopback')) '监听回环时配对串不可达（reason=loopback，与电脑版同判据）'

function Get-Sha256Hex([string]$Text) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    $hex = [System.BitConverter]::ToString($sha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($Text))).Replace('-', '').ToLower()
    $sha.Dispose()
    return $hex
}
$sides = @(
    @{ Name = '电脑版'; Dir = $NodeDir; Token = [string](Get-Prop $nodeCreate 'deviceToken'); Code = [string]$ctxNode.InviteCode },
    @{ Name = '手机端'; Dir = $JavaDir; Token = [string](Get-Prop $javaCreate 'deviceToken'); Code = [string]$ctxJava.InviteCode }
)
foreach ($side in $sides) {
    $groupText = Get-Content -Raw -LiteralPath (Join-Path $side.Dir 'group.json')
    Test-Ok (-not $groupText.Contains($side.Token)) ($side.Name + ' group.json 里没有明文设备令牌')
    Test-Ok ($groupText.Contains((Get-Sha256Hex $side.Token))) ($side.Name + ' group.json 里存的是令牌的 SHA-256（' + (Get-Sha256Hex $side.Token).Substring(0, 12) + '…）')
    Test-Ok (-not $groupText.Contains($side.Code)) ($side.Name + ' group.json 里没有明文配对码，只有 hash')
    Test-Ok (-not ($groupText -match '"invite"')) ($side.Name + ' 配对码用过即作废（group.json 里已无 invite）')
}

# LWW / 墓碑 / epoch 的显式断言（判在手机端响应上；电脑版那侧由逐字段 diff 覆盖）
$s12 = Get-JavaJson 'S12'; $s14 = Get-JavaJson 'S14'; $s15 = Get-JavaJson 'S15'; $s16 = Get-JavaJson 'S16'
$s17 = Get-JavaJson 'S17'; $s18 = Get-JavaJson 'S18'; $s21 = Get-JavaJson 'S21'
$s22 = Get-JavaJson 'S22'; $s23 = Get-JavaJson 'S23'
$s34 = Get-JavaJson 'S34'; $s35 = Get-JavaJson 'S35'; $s36 = Get-JavaJson 'S36'
$s40 = Get-JavaJson 'S40'; $s41 = Get-JavaJson 'S41'; $s42 = Get-JavaJson 'S42'; $s43 = Get-JavaJson 'S43'

$applied12 = Get-Prop $s12 'applied'
Test-Ok ((Get-Prop $applied12 'accepted') -eq 1) 'LWW#1 新记录被采纳（applied.accepted=1）'
$applied14 = Get-Prop $s14 'applied'
$s1after14 = Get-Record $s14 'session' 's1'
Test-Ok (((Get-Prop $applied14 'rejected') -eq 1) -and ((Get-Prop (Get-Prop $s1after14 'data') 'title') -eq '第一个会话')) 'LWW#2 updatedAt 更小的推送被拒（rejected=1，标题仍是旧值）'
$applied15 = Get-Prop $s15 'applied'
$s1after15 = Get-Record $s15 'session' 's1'
Test-Ok (((Get-Prop $applied15 'accepted') -eq 1) -and ((Get-Prop $s1after15 'device') -eq 'zeta')) 'LWW#3 updatedAt 相等时 device 字典序大者胜（zeta 赢）'
$applied16 = Get-Prop $s16 'applied'
$s1after16 = Get-Record $s16 'session' 's1'
Test-Ok (((Get-Prop $applied16 'rejected') -eq 1) -and ((Get-Prop $s1after16 'device') -eq 'zeta')) 'LWW#4 updatedAt 相等时 device 字典序小者被拒（phone-0 输）'

Test-Ok ((Get-Prop $s17 'collapsed') -eq 1) '墓碑#1 会话墓碑连带墓碑化它的消息（collapsed=1）'
$m1 = Get-Record $s18 'message' 'm1'
Test-Ok (((Get-Prop $m1 'deletedAt') -eq 2000) -and ($null -eq (Get-Prop $m1 'data')) -and ((Get-Prop $m1 'device') -eq 'phone-1')) '墓碑#2 消息墓碑字段由会话墓碑推导（updatedAt/device/deletedAt 与会话一致、data=null）'
$s1tomb = Get-Record $s18 'session' 's1'
Test-Ok (($null -eq (Get-Prop $s1tomb 'data')) -and ((Get-Prop $s1tomb 'deletedAt') -eq 2000)) '墓碑#3 会话墓碑本体 data=null'
Test-Ok ((Get-Prop $s21 'error') -eq 'records[0] 不是合法记录') '墓碑#4 设置/选中项的墓碑被判非法（400，整批拒绝）'
$applied22 = Get-Prop $s22 'applied'
Test-Ok ((Get-Prop $applied22 'accepted') -eq 1) '墓碑#5 提示词墓碑被采纳'

$settingsData = Get-Prop (Get-Record $s23 'settings' 'device-agnostic') 'data'
Test-Ok ((-not ($settingsData.Contains('apiKey'))) -and (-not ($settingsData.Contains('syncDeviceName')))) '白名单#1 设置的 apiKey / syncDeviceName 被丢掉'
Test-Ok ((Get-Prop $settingsData 'fontScale') -eq 'large') '白名单#2 fontScale 原样保留'
Test-Ok ((Get-Prop $settingsData 'location') -eq $null) '白名单#3 location=null 保留为 null'

Test-Ok (((Get-Prop (Get-Prop $s34 'group') 'hostDeviceId') -eq 'pc-1') -and ((Get-Prop (Get-Prop $s34 'group') 'epoch') -eq 2)) 'epoch#1 换主机成功且 epoch 1 → 2'
Test-Ok (((Get-Prop $s35 'error') -eq 'epoch_stale') -and ((Get-Prop (Get-Prop $s35 'group') 'epoch') -eq 2)) 'epoch#2 旧 epoch 换主机被拒（409 epoch_stale，带回当前组）'
Test-Ok (((Get-Prop $s36 'error') -eq $null) -and ((Get-Prop (Get-Prop $s36 'group') 'epoch') -eq 3)) 'epoch#3 再换回来 epoch 2 → 3'
Test-Ok ((Get-Prop $s40 'error') -eq 'epoch_stale') 'epoch#4 推送过期 epoch 被拒（409 epoch_stale）'
$applied41 = Get-Prop $s41 'applied'
Test-Ok (((Get-Prop $applied41 'accepted') -eq 0) -and ((Get-Prop $applied41 'rejected') -eq 0)) 'epoch#5 推送当前 epoch 通过（空推送 0 收 0 拒）'
$applied42 = Get-Prop $s42 'applied'
Test-Ok ((Get-Prop $s42 'error') -eq $null) 'epoch#6 epoch 不是整数时不做比较（与电脑版 Number.isInteger 同语义）'

Test-Ok (((Get-Prop $s43 'records') -eq 5) -and ((Get-Prop $s43 'tombstones') -eq 3) -and ((Get-Prop $s43 'settings') -eq 1) -and ((Get-Prop $s43 'sessions') -eq 0) -and ((Get-Prop $s43 'messages') -eq 0) -and ((Get-Prop $s43 'prompts') -eq 0)) ('health 计数：records=5 / tombstones=3 / settings=1 / 活会话·消息·提示词都是 0（实测 ' + (Get-Prop $s43 'records') + ' / ' + (Get-Prop $s43 'tombstones') + ' / ' + (Get-Prop $s43 'settings') + '）')

# ── 8. 数据文件层断言（同一份 JSON 可互换）─────────────────────────────────
Step 6 '数据文件层：两端落盘的记录逐字段一致'
$nodeData = (Get-Content -Raw -LiteralPath (Join-Path $NodeDir 'sync-data.json')) | ConvertFrom-Json -AsHashtable
$javaData = (Get-Content -Raw -LiteralPath (Join-Path $JavaDir 'sync-data.json')) | ConvertFrom-Json -AsHashtable
Test-Ok (($nodeData['format'] -eq 'chat-demo-sync') -and ($nodeData['version'] -eq 2)) '电脑版数据文件 format/version 正确'
Test-Ok (($javaData['format'] -eq 'chat-demo-sync') -and ($javaData['version'] -eq 2)) '手机端数据文件 format/version 正确'
$dataDiffs = New-Object System.Collections.ArrayList
$dataLeaves = 0
$dataLeafRef = [ref]$dataLeaves
Compare-JsonDeep -Left $nodeData['records'] -Right $javaData['records'] -Path '$records' -Diffs $dataDiffs -Leaves $dataLeafRef
Test-Ok ($dataDiffs.Count -eq 0) ('两端的记录表逐字段一致（比对 ' + $dataLeaves + ' 个字段，差异 ' + $dataDiffs.Count + ' 处）')
foreach ($d in $dataDiffs) { Write-Host ('        ' + $d) -ForegroundColor Red }
$expectedKeys = @('message:m1', 'prompt-selection:selected', 'prompt:p1', 'session:s1', 'settings:device-agnostic', 'message:m-big')
$missingKeys = @($expectedKeys | Where-Object { -not $javaData['records'].Contains($_) })
Test-Ok ($missingKeys.Count -eq 0) ('数据文件里有全部 6 条记录（会话/消息/设置/提示词/选中项 + 1MB 那条消息；缺 ' + $missingKeys.Count + ' 条）')
Test-Ok ((@($javaData['records'].Keys).Count) -eq (@($nodeData['records'].Keys).Count)) ('两端记录条数一致（' + (@($javaData['records'].Keys).Count) + ' 条）')
$nodeKeys = @($nodeData['records'].Keys)
$nodeKeysSorted = @($nodeKeys | Sort-Object)
Test-Ok ((($nodeKeys -join ',') -eq ($nodeKeysSorted -join ','))) '数据文件里的记录按主键排序（与电脑版 flush() 一致）'

# ── 7. 严格鉴权：手机监听 0.0.0.0（与电脑版的刻意差别）─────────────────────
Step 7 '严格鉴权（0.0.0.0）：局域网来源没令牌一律 401，本机回环可信'

$lanIps = @(Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
    Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' } |
    ForEach-Object { $_.IPAddress })
$lanIp = $null
if ($lanIps.Count -gt 0) { $lanIp = $lanIps[0] }

function Start-JavaHost([int]$Port, [string]$Bind, [string]$Dir, [string]$Token) {
    if (-not (Test-Path -LiteralPath $Dir)) { New-Item -ItemType Directory -Force -Path $Dir | Out-Null }
    $arguments = @('-cp', $Classes, 'dstools.HostSyncCli', '--dir', $Dir, '--port', "$Port", '--bind', $Bind)
    if ($Token) { $arguments += @('--token', $Token) }
    $proc = New-ServerProcess -File $Java -Arguments $arguments -WorkDir $Root
    $ready = ''
    for ($i = 0; $i -lt 200; $i++) {
        $line = $proc.StandardOutput.ReadLine()
        if ($null -eq $line) { break }
        if ($line -like 'SERVE_READY=*') { $ready = $line; break }
    }
    $null = $proc.StandardOutput.ReadToEndAsync()
    return [pscustomobject]@{ Proc = $proc; Ready = $ready; Base = 'https://127.0.0.1:' + $Port }
}

function Stop-JavaHost($Server) {
    if ($null -eq $Server) { return }
    $proc = $Server.Proc
    if ($proc -and -not $proc.HasExited) {
        try { $proc.StandardInput.Close() } catch { }
        if (-not $proc.WaitForExit(8000)) { Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue }
    }
}

$strictDir = Join-Path $Work 'strict'
$strict = $null
try {
    Test-PortFree $StrictPort '严格模式'
    $strict = Start-JavaHost -Port $StrictPort -Bind '0.0.0.0' -Dir $strictDir -Token ''
    Test-Ok ($strict.Ready -ne '') ('手机端主机已启动在 0.0.0.0:' + $StrictPort)

    $local = 'https://127.0.0.1:' + $StrictPort
    $lan = if ($lanIp) { 'https://' + $lanIp + ':' + $StrictPort } else { $null }
    if (-not (Wait-Health $local)) { throw '严格模式主机没起来' }

    $r = Invoke-Curl -Url ($local + '/api/health') -Tag 'strict-health-local'
    Test-Ok ($r.Status -eq 200) ('health 免令牌（本机来源，' + $r.Status + '）')
    $r = Invoke-Curl -Url ($local + '/api/state') -Tag 'strict-state-local'
    Test-Ok ($r.Status -eq 401) ('无令牌读全量 401（本机来源，实际 ' + $r.Status + '）')
    $strictEmptyBody = Join-Path $Work 'body-strict-empty.json'
    [System.IO.File]::WriteAllText($strictEmptyBody, '{"device":"x","records":[]}', $Utf8NoBom)
    $r = Invoke-Curl -Url ($local + '/api/sync') -Method 'POST' -BodyPath $strictEmptyBody -Tag 'strict-sync-local'
    Test-Ok ($r.Status -eq 401) ('无令牌推送 401（实际 ' + $r.Status + '）')

    if ($lan) {
        $r = Invoke-Curl -Url ($lan + '/api/health') -Tag 'strict-health-lan'
        Test-Ok ($r.Status -eq 200) ('health 免令牌（局域网来源，' + $r.Status + '）')
        $r = Invoke-Curl -Url ($lan + '/api/state') -Tag 'strict-state-lan'
        Test-Ok ($r.Status -eq 401) ('无令牌读全量 401（局域网来源，实际 ' + $r.Status + '）')
        $createBody = Join-Path $Work 'body-strict-create.json'
        [System.IO.File]::WriteAllText($createBody, '{"device":"lan-x"}', $Utf8NoBom)
        $r = Invoke-Curl -Url ($lan + '/api/group/create') -Method 'POST' -BodyPath $createBody -Tag 'strict-create-lan'
        Test-Ok ($r.Status -eq 401) ('局域网来源不能建组（未入组且没主口令，实际 ' + $r.Status + '）')
    } else {
        Write-Host '      （没找到局域网 IPv4，跳过「局域网来源」这一组）' -ForegroundColor DarkYellow
    }

    $createBody = Join-Path $Work 'body-strict-create-local.json'
    [System.IO.File]::WriteAllText($createBody, '{"device":"phone-self","name":"本机"}', $Utf8NoBom)
    $r = Invoke-Curl -Url ($local + '/api/group/create') -Method 'POST' -BodyPath $createBody -Tag 'strict-create-local'
    Test-Ok ($r.Status -eq 200) ('本机回环可以建组（无主口令时的引导路径，实际 ' + $r.Status + '）')
    $strictToken = ''
    $created = ConvertTo-JsonValue $r.Body
    if ($created -is [System.Collections.IDictionary]) { $strictToken = [string]$created['deviceToken'] }
    Test-Ok ($strictToken -ne '') '建组拿到了设备令牌'

    if ($lan -and $strictToken) {
        $headers = @(('Authorization: Bearer ' + $strictToken))
        $r = Invoke-Curl -Url ($lan + '/api/state') -Headers $headers -Tag 'strict-state-lan-token'
        Test-Ok ($r.Status -eq 200) ('局域网来源带设备令牌可以读全量（实际 ' + $r.Status + '）')
        $r = Invoke-Curl -Url ($lan + '/api/group') -Tag 'strict-group-lan'
        Test-Ok ($r.Status -eq 200) ('GET /api/group 是开放路由（局域网免令牌也能读，实际 ' + $r.Status + '）')
        $r = Invoke-Curl -Url ($lan + '/api/state') -Headers @('Authorization: Bearer wrong-token') -Tag 'strict-state-lan-wrong'
        Test-Ok ($r.Status -eq 401) ('局域网来源错令牌 401（实际 ' + $r.Status + '）')
    }
}
finally {
    Stop-JavaHost $strict
}

# ── 10. 主口令模式（0.0.0.0 + --token）──────────────────────────────────────
Step 8 '主口令模式（0.0.0.0 + 主口令）：tokenRequired=true，带主口令能建组/读数据'

$masterDir = Join-Path $Work 'master'
$masterToken = 'master-token-for-test'
$master = $null
try {
    Test-PortFree $MasterPort '主口令模式'
    $master = Start-JavaHost -Port $MasterPort -Bind '0.0.0.0' -Dir $masterDir -Token $masterToken
    Test-Ok ($master.Ready -ne '') ('手机端主机已启动在 0.0.0.0:' + $MasterPort + '（带主口令）')
    $local = 'https://127.0.0.1:' + $MasterPort
    $lan = if ($lanIp) { 'https://' + $lanIp + ':' + $MasterPort } else { $null }
    if (-not (Wait-Health $local)) { throw '主口令模式主机没起来' }

    $r = Invoke-Curl -Url ($local + '/api/health') -Tag 'master-health'
    $body = ConvertTo-JsonValue $r.Body
    Test-Ok ($r.Status -eq 200 -and $body['tokenRequired'] -eq $true) ('health 报 tokenRequired=true（' + $r.Status + '）')
    Test-Ok ($body['tls'] -eq $true -and (Test-Shape $body['certFingerprint'] '^[0-9a-f]{64}$')) 'health 报 tls=true 且指纹形状正确'

    if ($lan) {
        $createBody = Join-Path $Work 'body-master-create.json'
        [System.IO.File]::WriteAllText($createBody, '{"device":"lan-admin"}', $Utf8NoBom)
        $r = Invoke-Curl -Url ($lan + '/api/group/create') -Method 'POST' -BodyPath $createBody -Tag 'master-create-lan-noauth'
        Test-Ok ($r.Status -eq 401) ('局域网来源不带主口令不能建组（实际 ' + $r.Status + '）')
        $r = Invoke-Curl -Url ($lan + '/api/group/create') -Method 'POST' -BodyPath $createBody -Headers @(('Authorization: Bearer ' + $masterToken)) -Tag 'master-create-lan'
        Test-Ok ($r.Status -eq 200) ('带主口令可以从局域网建组（实际 ' + $r.Status + '）')
        $r = Invoke-Curl -Url ($lan + '/api/state') -Headers @(('Authorization: Bearer ' + $masterToken)) -Tag 'master-state'
        Test-Ok ($r.Status -eq 200) ('带主口令可以读全量（实际 ' + $r.Status + '）')
        $r = Invoke-Curl -Url ($lan + '/api/state') -Headers @('Authorization: Bearer nope') -Tag 'master-state-wrong'
        Test-Ok ($r.Status -eq 401) ('错令牌仍然 401（实际 ' + $r.Status + '）')
    }
}
finally {
    Stop-JavaHost $master
}

# ── 11. 汇总 ────────────────────────────────────────────────────────────────
Write-Host ''
if ($CleanWork -and (Test-Path -LiteralPath $Work)) {
    Remove-Item -LiteralPath $Work -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Host ('-' * 60)
Write-Host '对拍表（逐字段一致 = 归一出每次运行必变的字段后，递归比较无差异）' -ForegroundColor Cyan
$script:tableRows | Format-Table -AutoSize -Property Id, Name, Request, Status, Leaves, Diffs, Ok | Out-String -Width 200 | Write-Host

Write-Host '允许的差异（都已显式归一化或断言过，除此之外逐字段一致）：' -ForegroundColor Cyan
Write-Host '  1. time：每个响应的毫秒时间戳各取各的 now'
Write-Host '  2. group.createdAt / devices[].joinedAt / devices[].lastSeenAt / invite.expiresAt：各端自己的墙钟'
Write-Host '     （另外断言了 invite.expiresAt - createdAt ≈ 600000ms）'
Write-Host '  3. deviceToken / groupId / invite.code：随机值（另外断言了形状与「只存 hash」）'
Write-Host '  4. certFingerprint / tlsFingerprint：各端自己的证书（另外断言了 64 位小写十六进制 + 与本端证书文件一致）'
Write-Host '  5. pair.uri / pair.host / pair.candidates：由上面的随机值 + 本端端口拼成'
Write-Host '  6. 坏 JSON / 空请求体的 400 error 文案：JSON 解析报错来自运行时（V8 与 Java 文案不同），状态码一致'
Write-Host '  7. HTTP 头：电脑版带 Date / keep-alive，手机版带 Connection: close / X-Content-Type-Options'
Write-Host '  8. group.json 排版：电脑版 2 空格缩进，手机版紧凑单行（都是同一份 JSON）'
Write-Host '  9. 鉴权收紧：手机监听 0.0.0.0 时 /api/state、/api/sync、/api/group/{invite,host,revoke} 一律要设备令牌，'
Write-Host '     且「建组」只放行本机回环或带主口令——电脑版在回环 + 无口令时是全开的（见第 9/10 节断言）'
Write-Host ''
Write-Host "中间产物（可手动复看）：$Work" -ForegroundColor DarkGray
if ($script:fail -eq 0) {
    Write-Host "全部通过（$script:pass 项）" -ForegroundColor Green
} else {
    Write-Host "通过 $script:pass　失败 $script:fail" -ForegroundColor Red
    if ($script:diffDetails.Count -gt 0) {
        Write-Host '差异明细：' -ForegroundColor Red
        $script:diffDetails | ForEach-Object { Write-Host ('  ' + $_) -ForegroundColor Red }
    }
    exit 1
}
