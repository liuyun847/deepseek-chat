#!/usr/bin/env node
/**
 * 阶段 4「本机数据 ↔ 本机主机」+「多 pin 槽」的桌面交叉验证（不碰真机）。
 *
 * 为什么需要它
 * ============
 * 阶段 4 的核心是「手机 A 自己的 IndexedDB 能不能进 A 自己开的主机，主机里的变更能不能回 A」。
 * 这条链路在真机上要靠两台手机 + 装 APK 才能看，改一行就要重来一遍。本脚本把**两端都搬到电脑上**：
 *
 *   手机端主机  ← 与 APK 同一份源码（android/java/ds/app/host/*.java）用桌面 JDK 起起来
 *   手机端页面  ← 与 APK 同一份合并规则（src/services/sync/merge.ts + protocol.ts，用 tsc 编出来）
 *
 * 于是「A 的数据进没进主机、B 能不能看到 A 的会话、重复推会不会变两份、墓碑传不传得下去」
 * 全部能在命令行里断言，而且用的是**真代码**，不是另写一份模拟实现。
 *
 * 验的东西（逐条对应 STATUS 里的验收判据）
 * ======================================
 *   ① 鉴权：/api/host/* 没有本机口令 401；有口令但非回环来源 401；回环 + 口令 200
 *   ② A → 主机：A 的会话/消息推进主机后，主机里条数正确（B 能拉到的前提）
 *   ③ 幂等（去重）：同一份数据再推一轮，accepted=0、主机条数不变（「自己推给自己」不翻倍）
 *   ④ 增量：A 新增一条消息 → 只推 1 条
 *   ⑤ B → A：B 的会话进主机后，A 下一轮能把它落进自己的会话表（反方向）
 *   ⑥ 墓碑：A 删会话 → 主机与 B 都跟着删（不会被旧数据复活）
 *   ⑦ 落盘：sync-data.json 与内存条数一致、格式与电脑版同一份
 *   ⑧ 多 pin：分地址槽命中 / 回落默认槽 / 两边都没有 / 指纹不符，四种判据
 *   ⑨ 非回环来源：监听 0.0.0.0 时，从局域网地址带口令也进不来
 *
 * 用法
 *   node tools/local-host-check.mjs            # 全跑
 *   node tools/local-host-check.mjs --keep     # 保留 tmp/local-host-check 里的产物
 *
 * 退出码：0 全通过；1 有断言失败或环境缺失（缺 JDK / tsc 会在第一屏直接说清楚）。
 *
 * 只读边界：只写 tmp/local-host-check/（已 gitignore），不碰 sync-server、不碰真机数据。
 */

import { execFileSync, spawn } from 'node:child_process'
import fs from 'node:fs'
import https from 'node:https'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

import { certFingerprintFromDer } from '../sync-server/cert-fingerprint.mjs'

const toolsDir = path.dirname(fileURLToPath(import.meta.url))
const root = path.dirname(toolsDir)
const work = path.join(root, 'tmp', 'local-host-check')
const classesDir = path.join(work, 'classes')
const jsDir = path.join(work, 'js')
const dataDir = path.join(work, 'data')

/** 监听端口：与 host-sync-check.ps1 的 18790+ / 真机的 8788、7788 都错开 */
const PORT = 18810
const STRICT_PORT = 18811
const LAN_PORT = 18812
const RESTART_PORT = 18813

/** 本机内部口令（脚本自己造一个，只为证明「有口令 + 回环」才放行） */
const LOCAL_TOKEN = 'p4-local-token-0123456789abcdef'
/** 主口令：模拟「管理员用 curl 读 /api/state 核对主机里有几条」 */
const MASTER_TOKEN = 'p4-master-token'

const keep = process.argv.includes('--keep')

/** 起过的主机进程（收尾时统一杀干净：JVM 还开着文件时 Windows 上删不掉目录） */
const children = []

// ── 判定辅助 ─────────────────────────────────────────────────────────────────

let passed = 0
let failed = 0

/**
 * 记一条通过的断言。
 * @param {string} message 断言描述
 */
function ok(message) {
  passed += 1
  console.log('  [OK] ' + message)
}

/**
 * 记一条失败的断言（不中断，跑完再汇总）。
 * @param {string} message 断言描述
 * @param {unknown} [detail] 附加信息
 */
function bad(message, detail) {
  failed += 1
  console.log('  [!!] ' + message + (detail === undefined ? '' : ' → ' + detail))
}

/**
 * 断言并记账。
 * @param {boolean} condition 断言结果
 * @param {string} message 断言描述
 * @param {unknown} [detail] 失败时打印的附加信息
 * @returns {boolean} condition
 */
function check(condition, message, detail) {
  if (condition) ok(message)
  else bad(message, detail)
  return condition
}

/**
 * 段落标题。
 * @param {string} title 段落名
 */
function step(title) {
  console.log('')
  console.log('[' + title + ']')
}

// ── 环境 ─────────────────────────────────────────────────────────────────────

/**
 * 找 javac / java：优先 ~/.devtools/jdk17（与 tools/host-sync-check.ps1 同一份工具链）。
 *
 * @returns {{ javac: string, java: string }} 两个可执行文件
 */
function findJdk() {
  const home = os.homedir()
  const candidates = [path.join(home, '.devtools', 'jdk17'), process.env.JAVA_HOME ?? ''].filter(Boolean)
  for (const dir of candidates) {
    const javac = path.join(dir, 'bin', process.platform === 'win32' ? 'javac.exe' : 'javac')
    const java = path.join(dir, 'bin', process.platform === 'win32' ? 'java.exe' : 'java')
    if (fs.existsSync(javac) && fs.existsSync(java)) return { javac, java }
  }
  console.error('缺少 JDK17：先运行 tools/setup-toolchain.ps1（期望 ' + path.join(home, '.devtools', 'jdk17') + '）')
  process.exit(1)
}

/**
 * 找一个可用的本机局域网 IPv4（用于验证「非回环来源一律 401」）。
 *
 * @returns {string} IPv4 文本；找不到时空串
 */
function lanIpv4() {
  for (const [name, list] of Object.entries(os.networkInterfaces())) {
    if (/^(lo|docker|vEthernet|Loopback)/i.test(name)) continue
    for (const item of list ?? []) {
      if (item.family === 'IPv4' && !item.internal) return item.address
    }
  }
  return ''
}
// ── 编译手机端主机源码（与 APK 同源）─────────────────────────────────────────

/**
 * javac 编译 host/ 与桌面测试桩。
 *
 * @param {{ javac: string }} jdk JDK 路径
 * @returns {number} 编译的源文件数
 */
function compileHost(jdk) {
  const hostSrc = path.join(root, 'android', 'java', 'ds', 'app', 'host')
  const sources = fs
    .readdirSync(hostSrc)
    .filter((name) => name.endsWith('.java'))
    .map((name) => path.join(hostSrc, name))
  sources.push(path.join(root, 'tools', 'host-sync-cli', 'dstools', 'HostSyncCli.java'))
  fs.rmSync(classesDir, { recursive: true, force: true })
  fs.mkdirSync(classesDir, { recursive: true })
  execFileSync(jdk.javac, ['--release', '8', '-encoding', 'UTF-8', '-Xlint:all', '-d', classesDir, ...sources], {
    stdio: 'pipe',
  })
  return sources.length
}

// ── 编译页面的合并规则（与 APK 同源）─────────────────────────────────────────

/**
 * 用 tsc 把 protocol.ts / merge.ts 编成 ESM，供本脚本直接 import。
 *
 * 为什么编这两个文件就够了：合并规则全在 merge.ts（buildLocalRecords / planMerge /
 * collapseDeletedSessions / selectPulledRecords / applyPulledRecords / recordsToSnapshots），
 * 记录校验全在 protocol.ts（normalizeRecord / recordKey / compareRecords）。
 * 这条链路不碰 IndexedDB 与 localStorage，所以不需要浏览器环境。
 *
 * @returns {Promise<{ merge: object, protocol: object }>} 两个模块的导出
 */
async function compilePageRules() {
  const tsc = path.join(root, 'node_modules', 'typescript', 'bin', 'tsc')
  if (!fs.existsSync(tsc)) {
    console.error('缺少 typescript（node_modules/typescript）：先 pnpm install')
    process.exit(1)
  }
  fs.rmSync(jsDir, { recursive: true, force: true })
  fs.mkdirSync(jsDir, { recursive: true })
  // rspack 的 DefinePlugin 注入的两个编译期常量，桌面 tsc 需要占位声明
  const globals = path.join(work, 'globals.d.ts')
  fs.writeFileSync(
    globals,
    'declare const __API_ORIGIN__: string\ndeclare const __DS_BUILTIN_API_KEY__: string\n',
    'utf8'
  )
  execFileSync(
    process.execPath,
    [
      tsc,
      globals,
      path.join(root, 'src', 'services', 'sync', 'protocol.ts'),
      path.join(root, 'src', 'services', 'sync', 'merge.ts'),
      '--ignoreConfig',
      '--outDir',
      jsDir,
      '--module',
      'es2022',
      '--target',
      'es2022',
      '--moduleResolution',
      'bundler',
      '--skipLibCheck',
      '--strict',
    ],
    { stdio: 'pipe' }
  )
  const merge = await import(pathToFileURL(path.join(jsDir, 'services', 'sync', 'merge.js')).href)
  const protocol = await import(pathToFileURL(path.join(jsDir, 'services', 'sync', 'protocol.js')).href)
  return { merge, protocol }
}

// ── 起主机进程 ───────────────────────────────────────────────────────────────

/**
 * 起一个 HostSyncCli（真 TLS + 真 HTTP + 真数据文件）。
 *
 * @param {object} options 启动参数
 * @param {string} options.java java 可执行文件
 * @param {number} options.port 监听端口
 * @param {string} options.bind 监听地址
 * @param {string} options.dir 数据目录
 * @param {string} [options.localToken] 本机内部口令
 * @param {string} [options.masterToken] 主口令
 * @returns {{ process: object, ready: Promise<object>, log: () => string, stop: () => void }} 句柄
 */
function startHost(options) {
  const args = [
    '-cp',
    classesDir,
    'dstools.HostSyncCli',
    '--dir',
    options.dir,
    '--port',
    String(options.port),
    '--bind',
    options.bind,
    '--serve-ms',
    '600000',
  ]
  if (options.localToken) args.push('--local-token', options.localToken)
  if (options.masterToken) args.push('--token', options.masterToken)
  const child = spawn(options.java, args, { cwd: work, stdio: ['pipe', 'pipe', 'pipe'] })
  children.push(child)
  let output = ''
  child.stdout.setEncoding('utf8')
  child.stderr.setEncoding('utf8')
  child.stdout.on('data', (chunk) => {
    output += chunk
  })
  child.stderr.on('data', (chunk) => {
    output += chunk
  })
  const info = {}
  const ready = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('主机 30 秒没起来：' + output)), 30000)
    const poll = setInterval(() => {
      const line = output.split(/\r?\n/).find((item) => item.startsWith('SERVE_READY='))
      if (!line) return
      clearInterval(poll)
      clearTimeout(timer)
      for (const entry of output.split(/\r?\n/)) {
        const at = entry.indexOf('=')
        if (at > 0) info[entry.slice(0, at)] = entry.slice(at + 1)
      }
      resolve(info)
    }, 50)
  })
  return {
    process: child,
    ready,
    log: () => output,
    stop: () => {
      try {
        child.stdin.end()
      } catch {
        // 已经退了
      }
      child.kill()
    },
  }
}

// ── HTTPS 小工具（信任由「指纹固定」负责，所以这里 rejectUnauthorized:false）──

/**
 * 发一次 HTTPS 请求。
 *
 * @param {string} host 主机名/IP
 * @param {number} port 端口
 * @param {string} method 方法
 * @param {string} requestPath 路径
 * @param {object} [options] 选项（token / body）
 * @returns {Promise<{ status: number, body: any, raw: string, cert: object|null }>} 响应
 */
function request(host, port, method, requestPath, options = {}) {
  return new Promise((resolve, reject) => {
    const payload = options.body === undefined ? null : Buffer.from(JSON.stringify(options.body), 'utf8')
    const headers = {}
    if (payload) {
      headers['Content-Type'] = 'application/json'
      headers['Content-Length'] = String(payload.length)
    }
    if (options.token) headers.Authorization = 'Bearer ' + options.token
    let cert = null
    const req = https.request(
      {
        hostname: host,
        port,
        path: requestPath,
        method,
        headers,
        rejectUnauthorized: false,
        checkServerIdentity: () => undefined,
        agent: false,
        timeout: 20000,
      },
      (res) => {
        const chunks = []
        res.on('data', (chunk) => chunks.push(chunk))
        res.on('end', () => {
          const raw = Buffer.concat(chunks).toString('utf8')
          let body = null
          try {
            body = JSON.parse(raw)
          } catch {
            body = null
          }
          resolve({ status: res.statusCode ?? 0, body, raw, cert })
        })
      }
    )
    req.on('socket', (socket) => {
      socket.on('secureConnect', () => {
        const peer = socket.getPeerCertificate(false)
        if (peer && peer.raw) {
          cert = { raw: peer.raw, fingerprint: certFingerprintFromDer(peer.raw) }
        }
      })
    })
    req.on('timeout', () => {
      req.destroy(new Error('请求超时'))
    })
    req.on('error', reject)
    if (payload) req.write(payload)
    req.end()
  })
}
// ── 「手机端页面」模型：会话表 + 记账（对应 IndexedDB + chat-demo-sync）──────

/**
 * 造一条消息（只放同步用得到的字段；结构与 src/services/chat/types.ts 的 Message 一致）。
 *
 * @param {string} id 消息 id
 * @param {string} content 正文
 * @param {number} createdAt 创建时间
 * @returns {object} 消息
 */
const message = (id, content, createdAt) => ({
  id,
  role: 'user',
  content,
  createdAt,
})

/**
 * 造一个会话。
 *
 * @param {string} id 会话 id
 * @param {string} title 标题
 * @param {object[]} messages 消息列表
 * @param {number} updatedAt 更新时间
 * @returns {object} 会话
 */
const session = (id, title, messages, updatedAt) => ({
  id,
  title,
  createdAt: messages.length > 0 ? messages[0].createdAt : updatedAt,
  updatedAt,
  messages,
})

/**
 * 一台「设备」的页面模型：会话表 + 同步记账 + 设备 id。
 *
 * 对应真机上 runLocalHostSync 里的三样东西：db.loadAllSessions() 的返回值、
 * snapshots（chat-demo-sync/records）、settings.syncDeviceId。
 */
class DeviceModel {
  /**
   * @param {object} deps compilePageRules 的产物（merge + protocol）
   * @param {string} deviceId 设备 id（LWW 撞车时用来 tie-break）
   */
  constructor(deps, deviceId) {
    this.merge = deps.merge
    this.protocol = deps.protocol
    this.deviceId = deviceId
    /** 会话表（模拟 IndexedDB 被同步写回） */
    this.sessions = []
    /** 记账 key → RecordSnapshot */
    this.snapshots = new Map()
    /** 最近一轮的结果，供断言 */
    this.last = null
  }

  /**
   * 由当前会话表算本地记录（对应 buildLocalRecords）。
   *
   * @param {number} now 当前时间（注入，便于确定性断言）
   * @returns {{ records: Map<string,object>, snapshots: Map<string,object> }} 记录表与记账
   */
  build(now) {
    return this.merge.buildLocalRecords({
      sessions: this.sessions,
      snapshots: this.snapshots,
      device: this.deviceId,
      now,
    })
  }

  /**
   * 跑一轮「页面 ↔ 主机」同步：拉全量 → planMerge → 分批推 → 落地 → 记账。
   *
   * 与 src/services/sync/localHost.ts 的 runLocalHostSync 逐步骤对应，
   * 唯一差别是这里用 HTTP 端点、那边用桥调原生。
   *
   * @param {string} host 主机地址
   * @param {number} port 主机端口
   * @param {number} chunk 每次导入的记录条数
   * @param {number} now 当前时间
   * @returns {Promise<object>} 本轮结果
   */
  async round(host, port, chunk, now) {
    const built = this.build(now)
    const exported = await request(host, port, 'GET', '/api/host/export', { token: LOCAL_TOKEN })
    if (exported.status !== 200) throw new Error('导出失败：HTTP ' + exported.status)
    const remote = new Map(
      exported.body.records.map((record) => [this.protocol.recordKey(record.kind, record.id), record])
    )
    const plan = this.merge.planMerge(built.records, remote)
    let authoritative = plan.push.length === 0 ? exported.body.records : null
    let accepted = 0
    for (let offset = 0; offset < plan.push.length; offset += chunk) {
      const slice = plan.push.slice(offset, offset + chunk)
      const last = offset + chunk >= plan.push.length
      const imported = await request(host, port, 'POST', '/api/host/import', {
        token: LOCAL_TOKEN,
        body: { records: slice, includeState: last },
      })
      if (imported.status !== 200) {
        throw new Error('导入失败：HTTP ' + imported.status + ' ' + imported.raw)
      }
      accepted += imported.body.accepted
      if (last) authoritative = imported.body.records
    }
    if (!Array.isArray(authoritative)) throw new Error('最后一批没带回合并后的全量')
    const final = new Map(
      authoritative.map((record) => [this.protocol.recordKey(record.kind, record.id), record])
    )
    for (const [key, record] of built.records) {
      if (!final.has(key)) final.set(key, record)
    }
    this.merge.collapseDeletedSessions(final)
    const pulled = this.merge.selectPulledRecords(final, built.records)
    const applied = this.merge.applyPulledRecords(this.sessions, pulled)
    const byId = new Map(this.sessions.map((item) => [item.id, item]))
    for (const item of applied.upserts) byId.set(item.id, item)
    for (const id of applied.removed) byId.delete(id)
    this.sessions = [...byId.values()]
    // 记账 = 合并后的全量（与 saveSnapshots(recordsToSnapshots(finalRecords.values())) 同义）
    this.snapshots = new Map(
      this.merge.recordsToSnapshots(final.values()).map((snapshot) => [snapshot.key, snapshot])
    )
    this.last = {
      pushed: plan.push.length,
      accepted,
      pulled: pulled.length,
      applied: applied.upserts.length + applied.removed.length,
      total: final.size,
    }
    return this.last
  }

  /**
   * 按 id 取会话。
   *
   * @param {string} id 会话 id
   * @returns {object|undefined} 会话
   */
  sessionId(id) {
    return this.sessions.find((item) => item.id === id)
  }

  /**
   * 某个会话的消息条数。
   *
   * @param {string} id 会话 id
   * @returns {number} 条数
   */
  messageCount(id) {
    return this.sessionId(id)?.messages.length ?? 0
  }
}
// ── 主体 ─────────────────────────────────────────────────────────────────────

const jdk = findJdk()
fs.mkdirSync(work, { recursive: true })
fs.rmSync(dataDir, { recursive: true, force: true })

step('0 编译（与 APK 同一份源码）')
const sourceCount = compileHost(jdk)
ok('javac --release 8：' + sourceCount + ' 个源文件（android/java/ds/app/host/*.java + 桌面测试桩）')
const deps = await compilePageRules()
ok('tsc：protocol.ts + merge.ts 编成 ESM（页面侧合并规则，与 APK 同源）')

const host = startHost({
  java: jdk.java,
  port: PORT,
  bind: '127.0.0.1',
  dir: dataDir,
  localToken: LOCAL_TOKEN,
  masterToken: MASTER_TOKEN,
})
const info = await host.ready
ok(
  '主机起来了：127.0.0.1:' + info.PORT + '，strictAuth=' + info.STRICT_AUTH +
    '，本机内部路由=' + info.LOCAL_HOST_ROUTES
)
const bootFingerprint = String(info.SERVE_READY).split(' ')[1] ?? ''

try {
  // ── ① 鉴权 ────────────────────────────────────────────────────────────────
  step('1 鉴权：/api/host/* 只认「回环 + 本机口令」')
  const noToken = await request('127.0.0.1', PORT, 'GET', '/api/host/export')
  check(noToken.status === 401, '不带口令 → 401', noToken.status)
  const wrongToken = await request('127.0.0.1', PORT, 'GET', '/api/host/export', { token: MASTER_TOKEN })
  check(wrongToken.status === 401, '拿主口令冒充本机口令 → 401（两套凭证互不通用）', wrongToken.status)
  const withToken = await request('127.0.0.1', PORT, 'GET', '/api/host/export', { token: LOCAL_TOKEN })
  check(withToken.status === 200 && withToken.body.ok === true, '回环 + 本机口令 → 200', withToken.status)
  check(
    Array.isArray(withToken.body.records) && withToken.body.records.length === 0,
    '新主机导出 0 条记录',
    withToken.body.records?.length
  )
  check(
    withToken.body.format === 'chat-demo-sync',
    '导出带协议标识 format=chat-demo-sync',
    withToken.body.format
  )

  const badRecords = await request('127.0.0.1', PORT, 'POST', '/api/host/import', {
    token: LOCAL_TOKEN,
    body: { records: [{ kind: 'nope', id: 'x' }] },
  })
  check(badRecords.status === 400, 'records[0] 不合法 → 整批 400（不会半截入库）', badRecords.status)
  const afterBad = await request('127.0.0.1', PORT, 'GET', '/api/host/export', { token: LOCAL_TOKEN })
  check(afterBad.body.records.length === 0, '被拒的那批一条都没进库', afterBad.body.records.length)

  // ── ②③ A → 主机，且幂等（不重复）────────────────────────────────────────
  step('2 A 的数据进主机（第一次全量）')
  const modelA = new DeviceModel(deps, 'device-A')
  const t0 = 1700000000000
  modelA.sessions = [
    session('s-a1', 'A 的会话一', [message('m-a1', '你好', t0), message('m-a2', '在的', t0 + 1000)], t0 + 1000),
    session('s-a2', 'A 的会话二', [message('m-a3', '第二个会话', t0 + 2000)], t0 + 2000),
  ]
  const round1 = await modelA.round('127.0.0.1', PORT, 2, t0 + 3000)
  check(round1.pushed === 5, 'A 推出 5 条（2 会话 + 3 消息）', round1.pushed)
  check(round1.accepted === 5, '主机全收（accepted=5）', round1.accepted)
  check(round1.pulled === 0, '本轮没有要拉回来的（主机本来是空的）', round1.pulled)
  const hostState1 = await request('127.0.0.1', PORT, 'GET', '/api/state', { token: MASTER_TOKEN })
  check(hostState1.status === 200, '老的 /api/state 那条路仍然通（设备令牌/主口令）', hostState1.status)
  check(hostState1.body.records.length === 5, '主机里有 5 条记录（B 能拉到的前提）', hostState1.body.records.length)

  step('3 同一份数据再推一轮：不该翻倍（「自己推给自己」的去重）')
  const round2 = await modelA.round('127.0.0.1', PORT, 2, t0 + 10000)
  check(round2.pushed === 0, '记账让「本地没改过」成立，要推 0 条', round2.pushed)
  check(round2.pulled === 0, '要拉 0 条', round2.pulled)
  const hostState2 = await request('127.0.0.1', PORT, 'GET', '/api/state', { token: MASTER_TOKEN })
  check(hostState2.body.records.length === 5, '主机条数没变（仍是 5）', hostState2.body.records.length)

  // ── ④ 增量 ───────────────────────────────────────────────────────────────
  step('4 A 新增一条消息：只推它，主机跟着长')
  modelA.sessions = modelA.sessions.map((item) =>
    item.id === 's-a1'
      ? {
          ...item,
          updatedAt: t0 + 20000,
          messages: [...item.messages, message('m-a4', '又一条', t0 + 20000)],
        }
      : item
  )
  const round3 = await modelA.round('127.0.0.1', PORT, 2, t0 + 21000)
  check(round3.pushed === 1, '只推新增的那 1 条消息', round3.pushed)
  check(round3.pulled === 0, '不需要回拉', round3.pulled)
  const hostState3 = await request('127.0.0.1', PORT, 'GET', '/api/state', { token: MASTER_TOKEN })
  check(hostState3.body.records.length === 6, '主机 6 条', hostState3.body.records.length)

  // ── ⑤ B → A（反方向）────────────────────────────────────────────────────
  step('5 手机 B 连上这台主机：B 的会话进主机，A 下一轮看见它')
  const modelB = new DeviceModel(deps, 'device-B')
  modelB.sessions = [session('s-b1', 'B 的会话', [message('m-b1', 'B 说的', t0 + 30000)], t0 + 30000)]
  const roundB1 = await modelB.round('127.0.0.1', PORT, 3, t0 + 31000)
  check(roundB1.pushed === 2, 'B 推出 2 条（1 会话 + 1 消息）', roundB1.pushed)
  check(roundB1.pulled === 6, 'B 拉回 A 的 6 条（B 一开始是空的）', roundB1.pulled)
  check(modelB.sessions.length === 3, 'B 的界面上现在有 3 个会话（自己的 + A 的 2 个）', modelB.sessions.length)
  check(modelB.messageCount('s-a1') === 3, 'B 能看到 A 那个会话的 3 条消息', modelB.messageCount('s-a1'))

  const roundA2 = await modelA.round('127.0.0.1', PORT, 2, t0 + 32000)
  check(roundA2.pushed === 0, 'A 这一轮没有新东西要推', roundA2.pushed)
  check(roundA2.pulled === 2, 'A 拉回 B 的 2 条', roundA2.pulled)
  check(Boolean(modelA.sessionId('s-b1')), 'A 的会话列表里出现了 B 的会话（反向方向通）')
  check(modelA.messageCount('s-b1') === 1, 'A 能看到 B 那条消息', modelA.messageCount('s-b1'))

  // ── ⑥ 墓碑 ───────────────────────────────────────────────────────────────
  step('6 A 删掉一个会话：主机与 B 都跟着删（墓碑，不会被旧数据复活）')
  modelA.sessions = modelA.sessions.filter((item) => item.id !== 's-a2')
  const round4 = await modelA.round('127.0.0.1', PORT, 2, t0 + 40000)
  check(round4.pushed === 2, '推出会话墓碑 + 它名下消息的墓碑（2 条）', round4.pushed)
  const hostState4 = await request('127.0.0.1', PORT, 'GET', '/api/state', { token: MASTER_TOKEN })
  const sessionTombstone = hostState4.body.records.find(
    (record) => record.kind === 'session' && record.id === 's-a2'
  )
  check(
    Boolean(sessionTombstone) && sessionTombstone.deletedAt != null,
    '主机里那条会话成了墓碑（deletedAt 有值）'
  )
  const messageTombstone = hostState4.body.records.find(
    (record) => record.kind === 'message' && record.id === 'm-a3'
  )
  check(
    Boolean(messageTombstone) && messageTombstone.deletedAt != null,
    '它名下的消息也被连带墓碑化（collapseDeletedSessions）'
  )

  const roundB2 = await modelB.round('127.0.0.1', PORT, 3, t0 + 41000)
  check(roundB2.applied >= 1, 'B 落地了删除', roundB2.applied)
  check(!modelB.sessionId('s-a2'), 'B 的界面上那个会话已经没了')

  const roundA3 = await modelA.round('127.0.0.1', PORT, 2, t0 + 42000)
  check(
    roundA3.pulled === 0 && roundA3.pushed === 0,
    '删除不会被旧数据复活（A 下一轮 0 推 0 拉）',
    JSON.stringify(roundA3)
  )

  // ── ⑦ 落盘 ───────────────────────────────────────────────────────────────
  step('7 落盘：sync-data.json 与电脑版同一份格式')
  host.stop()
  await new Promise((resolve) => setTimeout(resolve, 500))
  const dataFile = path.join(dataDir, 'sync-data.json')
  check(fs.existsSync(dataFile), '数据文件已写盘：' + path.relative(root, dataFile))
  const stored = JSON.parse(fs.readFileSync(dataFile, 'utf8'))
  check(stored.format === 'chat-demo-sync' && stored.version === 2, '文件头 format/version 与电脑版一致')
  check(
    Object.keys(stored.records ?? {}).length === hostState4.body.records.length,
    '文件里的记录条数与内存一致',
    Object.keys(stored.records ?? {}).length + ' vs ' + hostState4.body.records.length
  )

  // ── ⑧ 多 pin ──────────────────────────────────────────────────────────────
  step('8 多 pin 槽：同一张证书下四种判据（分地址槽 → 默认槽 → 拒绝）')
  const simHost = startHost({
    java: jdk.java,
    port: LAN_PORT,
    bind: '127.0.0.1',
    dir: path.join(work, 'data-sim'),
    localToken: LOCAL_TOKEN,
  })
  const simInfo = await simHost.ready
  const realFingerprint = String(simInfo.SERVE_READY).split(' ')[1] ?? ''
  check(/^[0-9a-f]{64}$/.test(realFingerprint), '拿到主机真实证书指纹（64 位十六进制）', realFingerprint)
  const simHealth = await request('127.0.0.1', LAN_PORT, 'GET', '/api/health')
  check(
    simHealth.body.certFingerprint === realFingerprint &&
      simHealth.cert?.fingerprint === realFingerprint,
    '三处指纹一致：TLS 握手 / /api/health 自报 / 启动日志',
    [simHealth.body.certFingerprint, simHealth.cert?.fingerprint, realFingerprint]
      .map((item) => String(item).slice(0, 12))
      .join(' / ')
  )
  check(
    /^[0-9a-f]{64}$/.test(bootFingerprint) && bootFingerprint !== realFingerprint,
    '不同数据目录 = 不同证书（所以「按地址分槽」才有意义）',
    bootFingerprint.slice(0, 12) + ' vs ' + realFingerprint.slice(0, 12)
  )
  // 同一个数据目录再起一次：证书必须复用，否则已配对设备的 pin 全部失效
  simHost.stop()
  await new Promise((resolve) => setTimeout(resolve, 600))
  const restarted = startHost({
    java: jdk.java,
    port: RESTART_PORT,
    bind: '127.0.0.1',
    dir: path.join(work, 'data-sim'),
    localToken: LOCAL_TOKEN,
  })
  const restartedInfo = await restarted.ready
  const restartedFingerprint = String(restartedInfo.SERVE_READY).split(' ')[1] ?? ''
  check(
    restartedFingerprint === realFingerprint,
    '同一数据目录重启 → 证书复用（已配对设备的 pin 不会失效）',
    restartedFingerprint.slice(0, 12) + ' vs ' + realFingerprint.slice(0, 12)
  )
  restarted.stop()
  await new Promise((resolve) => setTimeout(resolve, 400))
  const simHost2 = startHost({
    java: jdk.java,
    port: LAN_PORT,
    bind: '127.0.0.1',
    dir: path.join(work, 'data-sim'),
    localToken: LOCAL_TOKEN,
  })
  await simHost2.ready
  const sim = (args) =>
    execFileSync(process.execPath, [path.join(toolsDir, 'tls-pin-sim.mjs'), ...args], {
      stdio: 'pipe',
      encoding: 'utf8',
    })
  const simUrl = 'https://127.0.0.1:' + LAN_PORT + '/api/health'
  const other = 'b'.repeat(64)
  try {
    sim(['--url', simUrl, '--pins', '127.0.0.1:' + LAN_PORT + '=' + realFingerprint])
    ok('分地址槽命中 → 放行（exit 0）')
  } catch (error) {
    bad('分地址槽命中应当放行', error.status)
  }
  try {
    sim(['--url', simUrl, '--pin', realFingerprint, '--pins', '10.9.9.9:7788=' + other])
    ok('本地址没单独固定 → 回落默认槽（老版本的单 pin 仍可用）')
  } catch (error) {
    bad('回落默认槽应当放行', error.status)
  }
  try {
    sim(['--url', simUrl, '--pins', '10.9.9.9:7788=' + other])
    bad('两边都没有时不该放行')
  } catch (error) {
    check(error.status === 2, '两边都没有 → 拒绝为 no-pin（exit 2，绝不放行）', error.status)
  }
  try {
    sim(['--url', simUrl, '--pins', '127.0.0.1:' + LAN_PORT + '=' + other])
    bad('指纹不匹配时不该放行')
  } catch (error) {
    check(error.status === 3, '分地址槽里是别的指纹 → 判定不匹配（exit 3）', error.status)
  }
  const selfTest = String(sim(['--self-test']))
  check(selfTest.includes('0 项失败'), '取值规则自检 6 项全过', selfTest.trim().split('\n').pop())
  simHost2.stop()

  // ── ⑨ 非回环来源 ──────────────────────────────────────────────────────────
  step('9 非回环来源：拿到口令也进不来（监听 0.0.0.0 时）')
  const lan = lanIpv4()
  if (!lan) {
    console.log('  [--] 本机没有局域网 IPv4，跳过这一项（真机上必然要验）')
  } else {
    const strictHost = startHost({
      java: jdk.java,
      port: STRICT_PORT,
      bind: '0.0.0.0',
      dir: path.join(work, 'data-lan'),
      localToken: LOCAL_TOKEN,
      masterToken: MASTER_TOKEN,
    })
    await strictHost.ready
    const fromLan = await request(lan, STRICT_PORT, 'GET', '/api/host/export', { token: LOCAL_TOKEN })
    check(fromLan.status === 401, '经 ' + lan + ' 访问 → 401（回环闸挡住的，不是口令问题）', fromLan.status)
    const fromLoopback = await request('127.0.0.1', STRICT_PORT, 'GET', '/api/host/export', {
      token: LOCAL_TOKEN,
    })
    check(fromLoopback.status === 200, '同一台机器回环访问 → 200（手机自己仍然能用）', fromLoopback.status)
    strictHost.stop()
  }
} finally {
  host.stop()
}

// 收尾：所有子进程先退掉，再删产物（Windows 上 JVM 占着文件会让 rm 报 EPERM）
for (const child of children) {
  try {
    child.kill()
  } catch {
    // 已经退了
  }
}
await new Promise((resolve) => setTimeout(resolve, 600))

step('汇总')
console.log('  通过 ' + passed + ' 项 / 失败 ' + failed + ' 项')
if (keep) {
  console.log('  产物保留在 ' + path.relative(root, work))
} else {
  try {
    fs.rmSync(work, { recursive: true, force: true, maxRetries: 8, retryDelay: 200 })
  } catch (error) {
    // 清理失败不影响判定结论：只提示一下，别把一次全通过跑成退出码 1
    console.log('  (产物没删干净，可手动删 ' + path.relative(root, work) + '：' + error.code + ')')
  }
}
process.exit(failed === 0 ? 0 : 1)
