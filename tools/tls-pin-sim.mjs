#!/usr/bin/env node
/**
 * 用 Node 模拟 Android 的「自签证书指纹固定」判据，验证三种情况。
 *
 * 为什么需要这个工具
 * ==================
 * 指纹固定真正的执法点只有一处：android/java/ds/app/MainActivity.java 的
 * onReceivedSslError。它跑在手机里，改一行就要重新出 APK、装包、连 Wi-Fi，无法在
 * CI 或命令行里回归。本工具把那段 Java 的判断逐条搬到 Node，用同一张证书、同一套
 * 字节做等价验证，于是「没 pin 拒、错 pin 拒、对 pin 通」在命令行就能证明。
 *
 * 判据（与 MainActivity.onReceivedSslError + pinForUrl 逐条对应）
 * ==================================================
 *   0. 前提：平台（Android 的 WebView / 这里的 Node）**不信任**这张自签证书，
 *      所以走到了 onReceivedSslError。等价写法是 rejectUnauthorized: false ——
 *      不是「关掉校验」，而是「先接上，再由下面这段自己判」。
 *   1. Java:  String pinned = pinForUrl(error.getUrl())  —— 先查 host:port 那一格
 *             （syncTlsPins），查不到才回落到旧的单槽 syncTlsPin。
 *      这里：  --pins "host:port=指纹;…" 是分地址槽，--pin 是默认槽，取值顺序相同
 *              （见 resolvePin，键的规范与 MainActivity.pinKey 一致）。
 *   2. Java:  if (!pinned.isEmpty())   —— 两边都没有 → 直接 handler.cancel()，不允许 TOFU。
 *      这里：  解析出来为空 → 判定 rejected-no-pin，主动断开、不发请求。
 *   3. Java:  digest = SHA-256(cert.getEncoded())，格式化成小写十六进制（%02x × 32）。
 *      这里：  certFingerprintFromDer(socket.getPeerCertificate().raw)，同一份实现
 *              （sync-server/cert-fingerprint.mjs）—— 服务端也是用它算的。
 *   4. Java:  if (pinned.equals(hex)) handler.proceed(); 否则落到 cancel()。
 *      这里：  pinned === actual → 放行并真正发出 HTTP 请求；否则主动断开。
 *
 * 用法
 *   node tools/tls-pin-sim.mjs --url https://127.0.0.1:7798 [--pin <指纹>] [--path /api/health]
 *   node tools/tls-pin-sim.mjs --url https://127.0.0.1:7798 --pin none     # 显式「没有指纹」
 *   node tools/tls-pin-sim.mjs --url https://127.0.0.1:7798 --pins "127.0.0.1:7798=<指纹>;10.0.0.2:7788=<别的指纹>"
 *   node tools/tls-pin-sim.mjs --self-test     # 不联网，只验「分地址槽 → 默认槽」的取值规则
 *
 * 退出码（便于 shell 断言）
 *   0  accepted            指纹匹配，请求成功
 *   2  rejected-no-pin     没有指纹 → 拒绝（= Android 的 cancel）
 *   3  rejected-mismatch   指纹不匹配 → 拒绝（= Android 的 cancel）
 *   1  其它失败（连不上、参数错、服务端返回非 200）
 *
 * 只读：不写任何文件，不改服务端状态（默认打 /api/health）。
 */

import https from 'node:https'

import {
  certFingerprintFromDer,
  normalizeCertFingerprint,
} from '../sync-server/cert-fingerprint.mjs'

/** 解析 --key value / --flag 形式的参数（与 sync-server/server.mjs 同款，保持用法一致） */
function parseArgs(argv) {
  const out = {}
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i]
    if (!arg.startsWith('--')) continue
    const key = arg.slice(2)
    const next = argv[i + 1]
    const value = next === undefined || next.startsWith('--') ? true : next
    if (value !== true) i += 1
    out[key] = value
  }
  return out
}

const args = parseArgs(process.argv.slice(2))

if (args.help || (!args.url && !args['self-test'])) {
  console.log(
    [
      '用法: node tools/tls-pin-sim.mjs --url https://127.0.0.1:7798 [--pin <64 位十六进制>|none] [--path /api/health]',
      '      node tools/tls-pin-sim.mjs --url … --pins "host:port=指纹;host:port=指纹"',
      '      node tools/tls-pin-sim.mjs --self-test',
      '',
      '  --url       同步服务地址（必须 https）',
      '  --pin       默认槽的指纹（老版本唯一的那个键）；可带冒号/空格。none 或不写 = 没有',
      '  --pins      分地址槽，多组用 ; 分隔；每组的键是 host:port（与 MainActivity.pinKey 同规则）',
      '  --path      握手成功后请求的路径，默认 /api/health',
      '  --self-test 不联网，只验「分地址槽 → 默认槽」的取值规则',
      '',
      '退出码: 0=accept 2=no-pin 3=mismatch 1=其它失败',
    ].join('\n')
  )
  process.exit(args.help ? 0 : 1)
}

/**
 * 把 URL 收敛成分地址槽的键：与 MainActivity.pinKey / src/services/sync/tls.ts 的
 * pinKeyFromServer **逐条一致**（主机名小写、IPv6 去方括号、省略端口按 443）。
 *
 * @param {string} text 地址（可带 scheme 与路径，也可只写 host:port）
 * @returns {string} "host:port"；解析不出来时空串
 */
function pinKeyOf(text) {
  const raw = String(text ?? '').trim()
  if (!raw) return ''
  const withScheme = /^[a-z][a-z0-9+.-]*:\/\//i.test(raw) ? raw : 'https://' + raw
  let url
  try {
    url = new URL(withScheme)
  } catch {
    return ''
  }
  let host = url.hostname.toLowerCase()
  if (host.startsWith('[') && host.endsWith(']')) host = host.slice(1, -1)
  const port = url.port || '443'
  return host && port ? host + ':' + port : ''
}

/**
 * 解析 --pins 的取值。
 *
 * @param {string|undefined} text "host:port=指纹;host:port=指纹"
 * @returns {Map<string,string>} 键 → 规范指纹（非法项直接丢掉并打一行警告）
 */
function parsePins(text) {
  const pins = new Map()
  if (text === undefined || text === true) return pins
  for (const part of String(text).split(';')) {
    const piece = part.trim()
    if (!piece) continue
    const at = piece.lastIndexOf('=')
    if (at <= 0) {
      console.warn('[sim] 忽略看不懂的 --pins 项：%s（应为 host:port=指纹）', piece)
      continue
    }
    const key = pinKeyOf(piece.slice(0, at))
    const fingerprint = normalizeCertFingerprint(piece.slice(at + 1))
    if (!key || !fingerprint) {
      console.warn('[sim] 忽略非法的 --pins 项：%s', piece)
      continue
    }
    pins.set(key, fingerprint)
  }
  return pins
}

/**
 * 判据本体之一：这个地址该用哪个指纹（与 MainActivity.pinForUrl 逐条对应）。
 *
 * @param {Map<string,string>} pins 分地址槽
 * @param {string} url 目标地址
 * @param {string} fallback 默认槽（规范指纹；空串表示没有）
 * @returns {{ key: string, pin: string, source: 'scoped'|'default'|'none' }}
 */
function resolvePin(pins, url, fallback) {
  const key = pinKeyOf(url)
  const scoped = key ? pins.get(key) : undefined
  if (scoped) return { key, pin: scoped, source: 'scoped' }
  if (fallback) return { key, pin: fallback, source: 'default' }
  return { key, pin: '', source: 'none' }
}

// ── --self-test：不联网，只验取值规则（分地址槽 → 默认槽 → 拒绝）──────────────
if (args['self-test']) {
  const real = 'a'.repeat(64)
  const other = 'b'.repeat(64)
  const cases = [
    {
      name: '分地址槽命中',
      pins: new Map([['192.168.1.7:8788', real]]),
      url: 'https://192.168.1.7:8788/api/health',
      fallback: '',
      expect: { pin: real, source: 'scoped' },
    },
    {
      name: '分地址槽未命中 → 回落到默认槽（老版本的单 pin）',
      pins: new Map([['10.0.0.2:7788', other]]),
      url: 'https://192.168.1.7:8788/api/health',
      fallback: real,
      expect: { pin: real, source: 'default' },
    },
    {
      name: '两边都没有 → 拒绝（不允许 TOFU）',
      pins: new Map([['10.0.0.2:7788', other]]),
      url: 'https://192.168.1.7:8788/api/health',
      fallback: '',
      expect: { pin: '', source: 'none' },
    },
    {
      name: '同一台机器换端口 = 不同的格',
      pins: new Map([['192.168.1.7:8788', real]]),
      url: 'https://192.168.1.7:8789/api/health',
      fallback: '',
      expect: { pin: '', source: 'none' },
    },
    {
      name: '省略端口按 443 归一',
      pins: new Map([['sync.example.com:443', real]]),
      url: 'https://sync.example.com/api/health',
      fallback: '',
      expect: { pin: real, source: 'scoped' },
    },
    {
      name: 'IPv6 去掉方括号后也能对上',
      pins: new Map([['::1:8788', real]]),
      url: 'https://[::1]:8788/api/health',
      fallback: '',
      expect: { pin: real, source: 'scoped' },
    },
  ]
  let failed = 0
  for (const item of cases) {
    const got = resolvePin(item.pins, item.url, item.fallback)
    const pass = got.pin === item.expect.pin && got.source === item.expect.source
    if (!pass) failed += 1
    console.log('[sim] %s %s → pin=%s source=%s', pass ? 'OK  ' : 'FAIL', item.name,
      got.pin ? got.pin.slice(0, 8) + '…' : '(空)', got.source)
  }
  console.log('[sim] 结论：%d 项通过 / %d 项失败', cases.length - failed, failed)
  process.exit(failed === 0 ? 0 : 1)
}

const target = new URL(String(args.url))
if (target.protocol !== 'https:') {
  console.error('[sim] --url 必须是 https 地址')
  process.exit(1)
}
const requestPath = String(args.path ?? '/api/health')
// 'none' 与「没写 --pin」都表示默认槽里没有指纹
const rawPin = args.pin === 'none' || args.pin === undefined ? '' : String(args.pin)
const defaultPin = rawPin ? normalizeCertFingerprint(rawPin) : ''
if (rawPin && !defaultPin) {
  console.error('[sim] --pin 不是合法的 SHA-256 指纹（去掉冒号/空格后应为 64 位十六进制）：' + rawPin)
  process.exit(1)
}
const pins = parsePins(args.pins)
const resolved = resolvePin(pins, String(args.url), defaultPin)
const pin = resolved.pin

console.log('[sim] 目标 %s%s', target.origin, requestPath)
console.log('[sim] 分地址槽 %d 格，本目标是 %s → %s', pins.size, resolved.key || '(键解析不出来)',
  resolved.source === 'scoped' ? '命中分地址槽' : resolved.source === 'default' ? '回落到默认槽' : '两边都没有')
console.log('[sim] 手机里的指纹：%s', pin || '（没有 → 按 Android 判据应当拒绝）')

/**
 * 判据本体：与 onReceivedSslError 一一对应。
 *
 * 「这个地址该用哪个指纹」已经由 {@link resolvePin} 按 pinForUrl 的规则算好了，
 * 这里只做最后那一步比值（与 Java 里 pinned.equals(hex) 同构）。
 *
 * @param der 证书 DER（Uint8Array / Buffer）
 * @param pinned 为该地址解析出的指纹（规范格式；空串表示两边都没有）
 * @returns {{ accepted: boolean, code: string, actual: string }}
 */
function judgeCertificate(der, pinned) {
  const actual = certFingerprintFromDer(der)
  if (!pinned) {
    // Java: if (!syncTlsPin.isEmpty()) { ... } 否则一路落到 handler.cancel()
    return { accepted: false, code: 'rejected-no-pin', actual }
  }
  // Java: if (syncTlsPin.equals(hex.toString())) { handler.proceed(); return; } → handler.cancel()
  return { accepted: pinned === actual, code: pinned === actual ? 'accepted' : 'rejected-mismatch', actual }
}

/**
 * 起一次 HTTPS 请求，在握手完成的那一刻做判定；不通过就立刻断开。
 *
 * @returns {Promise<{ code: string, actual: string, status?: number, body?: string, note?: string }>}
 */
const attempt = () =>
  new Promise((resolve) => {
    let verdict = null
    let settled = false
    const finish = (value) => {
      if (settled) return
      settled = true
      resolve(value)
    }

    const req = https.request(
      {
        protocol: 'https:',
        hostname: target.hostname,
        port: target.port || 443,
        path: requestPath,
        method: 'GET',
        // 前提 0：不信任这张自签证书，等价于「Android 走进 onReceivedSslError」
        rejectUnauthorized: false,
        checkServerIdentity: () => undefined,
        agent: false,
        timeout: 8000,
      },
      (res) => {
        const chunks = []
        res.on('data', (chunk) => chunks.push(chunk))
        res.on('end', () => {
          const body = Buffer.concat(chunks).toString('utf8')
          finish({
            code: verdict ? verdict.code : 'accepted',
            actual: verdict ? verdict.actual : '',
            status: res.statusCode,
            body,
          })
        })
      }
    )

    req.on('socket', (socket) => {
      socket.on('secureConnect', () => {
        const cert = socket.getPeerCertificate(false)
        if (!cert || !cert.raw) {
          finish({ code: 'no-certificate', actual: '' })
          req.destroy()
          return
        }
        verdict = judgeCertificate(cert.raw, pin)
        if (!verdict.accepted) {
          // 判定不通过：断连接，请求一个字节都不发出去（Android 侧是 handler.cancel()）
          req.destroy()
          finish({ code: verdict.code, actual: verdict.actual })
        }
      })
    })

    req.on('timeout', () => {
      finish({ code: 'timeout', actual: '' })
      req.destroy()
    })
    req.on('error', (error) => {
      // 被我们自己 destroy 的请求会带一个 ECONNRESET；有 verdict 时以 verdict 为准
      if (verdict && !verdict.accepted) return
      finish({ code: 'error', actual: '', note: error.message })
    })
    req.end()
  })

const result = await attempt()

console.log('[sim] 服务端实际指纹：%s', result.actual || '（没拿到证书）')
if (result.code === 'accepted') {
  console.log('[sim] 判定：accepted —— 指纹一致，已放行；HTTP %s', result.status)
  if (result.body) console.log('[sim] 响应前 200 字节：%s', result.body.slice(0, 200))
  process.exit(result.status === 200 ? 0 : 1)
}
if (result.code === 'rejected-no-pin') {
  console.log('[sim] 判定：rejected-no-pin —— 没有指纹，按 Android 判据必须 cancel（不允许 TOFU）')
  process.exit(2)
}
if (result.code === 'rejected-mismatch') {
  console.log('[sim] 判定：rejected-mismatch —— 指纹不匹配，按 Android 判据 cancel')
  process.exit(3)
}
console.error('[sim] 失败：%s %s', result.code, result.note ?? '')
process.exit(1)
