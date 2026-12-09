/**
 * 手机当「局域网数据主机」在页面侧的入口（安卓壳）。
 *
 * 为什么要有这一层
 * ================
 * 「数据主机」是原生侧的服务（android/java/ds/app/host/HostServer）：自签 HTTPS 监听局域网，
 * 端点 /api/health、/api/state、/api/sync、/api/group/*，与电脑版 sync-server 同一套协议。
 * 页面要开关它、改端口、设主口令、管组与配对码，这些都只能走桥：
 *
 *   page ──► window.__dsHost.start() / setPort() / group()…  （android/shell/shell.js 注入的 shim）
 *        ──► window.__DS_BRIDGE__.startHost()…              （MainActivity.Bridge → HostServer）
 *        ◄── HostServer.Status#toJson 的 JSON               （shim 解析成对象，本层再收窄成类型）
 *
 * 网页/浏览器里没有这两层：{@link phoneHostAvailable} 为 false，设置里「手机主机」整个 tab 不出现；
 * 真有调用落进来也一律返回 null / ok:false，**不抛异常** —— 界面不必到处判运行形态
 * （处理方式与 tls.ts、scan.ts 一致）。
 *
 * 字段与错误 code 的唯一定义处在原生侧（HostServer.Status#toJson 与它的错误常量），这里只做
 * 「类型 + 容错」，不另立规则。组与配对码的形状与电脑版 /api/group 完全一致，所以直接复用
 * api.ts 的类型与解析器（parseGroup / parsePair / parseInvite），不写第二份。
 */

import {
  parseGroup,
  parseInvite,
  parsePair,
  type GroupInfo,
  type InviteInfo,
  type PairInfo,
} from './api.js'
import { normalizeRecord, type SyncRecord } from './protocol.js'
import { normalizeCertFingerprint } from './tls.js'

/**
 * 原生侧的状态快照（与 HostServer.Status#toJson 逐字段对应）。
 *
 * 各字段都是「规范化后」的形态：读到的字符串原样、数字给 0、布尔给 false —— 界面因此不用
 * 判 undefined；是否有值仍按语义字段判断（running / error / certFingerprint / groupId）。
 */
export type PhoneHostStatus = {
  running: boolean
  service: string
  version: string
  /** 监听端口 */
  port: number
  /** 监听地址（0.0.0.0 表示局域网可达） */
  bindAddress: string
  /** 监听 0.0.0.0 时业务端点一律要令牌 */
  strictAuth: boolean
  /** 是否设了主口令 */
  tokenRequired: boolean
  /** 64 位小写十六进制；还没生成过证书时为空串 */
  certFingerprint: string
  certSubject: string
  certSan: string
  /** 证书到期时间（UTC 毫秒）；没生成过证书为 0 */
  certExpiresAt: number
  /** 这份证书是不是本次刚生成的 */
  certCreated: boolean
  /** 组 id；没入组为空串 */
  groupId: string
  /** 主机设备 id；没入组为空串 */
  groupHostDeviceId: string
  /** 组成员数 */
  groupDevices: number
  /** 组 epoch（换主机计数）；没入组为 0 */
  groupEpoch: number
  /** 同步记录条数 */
  records: number
  /** 数据文件路径（只给本机界面看） */
  dataFile: string
  /** 组文件路径（只给本机界面看） */
  groupFile: string
  /** 启动时间（UTC 毫秒）；没启动过为 0 */
  startedAt: number
  /** 已处理请求数 */
  requests: number
  /** 最近一次启动失败原因；空串 = 没有错误 */
  error: string
}

/** 组相关调用的错误 code（原生侧定稿的取值）；界面按它选文案键，不认识的回落 error 原文 */
export type PhoneHostErrorCode =
  | 'not_running'
  | 'group_exists'
  | 'no_group'
  | 'missing_device'
  | 'unknown_device'
  // 移除的正是主机自己：界面上不会走到（主机那一行不显示「移除」），留着是为了如实收窄原生取值
  | 'host_self'

/** 已知错误 code；顺序无关，只用于收窄（与原生侧的错误常量一一对应） */
const ERROR_CODES: readonly string[] = [
  'not_running',
  'group_exists',
  'no_group',
  'missing_device',
  'unknown_device',
  'host_self',
]

/**
 * 是不是已知的错误 code。
 * @param code 原生给的 code（可能是任意字符串、也可能没有）
 * @returns true 时调用方可以安全地拿它去映射文案键
 */
export const isPhoneHostErrorCode = (code: unknown): code is PhoneHostErrorCode =>
  typeof code === 'string' && ERROR_CODES.includes(code)

/**
 * 组操作（读组 / 建组 / 移除成员）的返回。
 *
 * 与电脑版 /api/group 的响应不同：这里把 code 与 error 都收敛成字符串（缺了就是空串），
 * 界面按 code 选文案、按 error 显示原生原文，不必判 undefined。
 */
export type PhoneHostGroupResult = {
  ok: boolean
  group: GroupInfo | null
  /** 原生给的错误 code（可能是空串：桥没有这个能力时） */
  code: string
  /** 原生给的错误原文，例如「端口 8788 已被占用」 */
  error: string
}

/** 建组结果；deviceToken 留在原生侧（设备令牌不该进页面），所以这里不往外给 */
export type PhoneHostCreateGroupResult = {
  ok: boolean
  group: GroupInfo | null
  invite: InviteInfo | null
  /** 自签证书指纹（64 位小写十六进制）；还没生成证书时为空串 */
  certFingerprint: string
  pair: PairInfo | null
  code: string
  error: string
}

/** 生成配对码的结果：码 + 证书指纹 + 二维码内容 */
export type PhoneHostInviteResult = {
  ok: boolean
  invite: InviteInfo | null
  certFingerprint: string
  pair: PairInfo | null
  code: string
  error: string
}

/** 移除成员的结果：成功时带回新的组信息 */
export type PhoneHostRevokeResult = {
  ok: boolean
  group: GroupInfo | null
  code: string
  error: string
}

/**
 * 壳层 shim（android/shell/shell.js 注入的 window.__dsHost）。
 *
 * 方法全部声明成可选：壳层是分阶段补齐的（阶段 2 只有 start/stop/status）。少一个方法时
 * 本层按「调用失败」处理（返回 null / ok:false），而不是把异常抛进界面。
 * 返回值用 unknown：shim 已经解析过 JSON，但老壳层也可能直接回字符串，容错都在本层做。
 */
type PhoneHostShim = {
  available: boolean
  status?(): unknown
  start?(): unknown
  stop?(): unknown
  setPort?(port: number): unknown
  setMasterToken?(token: string): unknown
  group?(): unknown
  createGroup?(deviceId: string, deviceName: string, groupName: string): unknown
  invite?(): unknown
  revoke?(deviceId: string): unknown
  importRecords?(payload: string): unknown
  exportState?(): unknown
}

declare global {
  interface Window {
    /** 安卓壳注入的数据主机桥；浏览器里不存在 */
    __dsHost?: PhoneHostShim
  }
}

/** 取壳层 shim；浏览器里、或壳层没提供主机桥（available 不为 true）时为 null */
const shim = (): PhoneHostShim | null => {
  if (typeof window === 'undefined') {
    return null
  }
  const value = window.__dsHost
  return value && value.available === true ? value : null
}

/**
 * 调一次桥方法。
 * @param call 真正的调用（延迟到这里的 try 里执行，桥抛异常也不会冒到界面）
 * @returns 桥的原始返回值；方法不存在或抛异常时 null
 */
const invoke = (call: () => unknown): unknown => {
  try {
    return call()
  } catch {
    return null
  }
}

/**
 * 桥回的 JSON（字符串或已解析的对象）→ 普通对象。
 * @param raw 桥的原始返回值
 * @returns 对象；字符串解析失败、或不是对象（数组/null）时 null
 */
const asRecord = (raw: unknown): Record<string, unknown> | null => {
  let value = raw
  if (typeof value === 'string') {
    try {
      value = JSON.parse(value)
    } catch {
      return null
    }
  }
  if (!value || typeof value !== 'object' || Array.isArray(value)) {
    return null
  }
  return value as Record<string, unknown>
}

const asString = (value: unknown): string => (typeof value === 'string' ? value : '')

const asNumber = (value: unknown): number =>
  typeof value === 'number' && Number.isFinite(value) ? value : 0

const asBoolean = (value: unknown): boolean => value === true

/**
 * 状态 JSON → {@link PhoneHostStatus}。
 * @param raw 桥回的原始值（JSON 字符串或对象）
 * @returns 规范化后的状态；解析不出来时 null（界面据此显示「读不到状态」）
 */
const parseStatus = (raw: unknown): PhoneHostStatus | null => {
  const record = asRecord(raw)
  if (!record) {
    return null
  }
  return {
    running: asBoolean(record.running),
    service: asString(record.service),
    version: asString(record.version),
    port: asNumber(record.port),
    bindAddress: asString(record.bindAddress),
    strictAuth: asBoolean(record.strictAuth),
    tokenRequired: asBoolean(record.tokenRequired),
    // 原生存的已经是规范格式，这里再收敛一次：手改过 SharedPreferences 的旧值带冒号也不会漏过
    certFingerprint: normalizeCertFingerprint(record.certFingerprint),
    certSubject: asString(record.certSubject),
    certSan: asString(record.certSan),
    certExpiresAt: asNumber(record.certExpiresAt),
    certCreated: asBoolean(record.certCreated),
    groupId: asString(record.groupId),
    groupHostDeviceId: asString(record.groupHostDeviceId),
    groupDevices: asNumber(record.groupDevices),
    groupEpoch: asNumber(record.groupEpoch),
    records: asNumber(record.records),
    dataFile: asString(record.dataFile),
    groupFile: asString(record.groupFile),
    startedAt: asNumber(record.startedAt),
    requests: asNumber(record.requests),
    error: asString(record.error),
  }
}

/**
 * 组信息：形状与电脑版 /api/group 的 group 完全相同，直接交给 api.ts 的解析器。
 * @param value 桥回的 group 字段
 * @returns 组信息；缺失或形状不对时 null（界面按「还没有组」处理）
 */
const groupOrNull = (value: unknown): GroupInfo | null => {
  if (!value) {
    return null
  }
  try {
    return parseGroup(value)
  } catch {
    return null
  }
}

/**
 * 配对码：语义与电脑版的 invite 一致。
 * @param value 桥回的 invite 字段
 * @returns 配对码；缺失或形状不对时 null
 */
const inviteOrNull = (value: unknown): InviteInfo | null => {
  if (!value) {
    return null
  }
  try {
    return parseInvite(value)
  } catch {
    return null
  }
}

/**
 * 本环境有没有数据主机可管。
 * @returns 安卓壳里（桥可用）true；浏览器里 false —— 设置界面据此决定要不要渲染该 tab
 */
export const phoneHostAvailable = (): boolean => shim() !== null

/**
 * 读一次状态（不启不停，适合轮询）。
 * @returns 当前状态；浏览器里、或桥没这个方法时 null
 */
export const phoneHostStatus = (): PhoneHostStatus | null => {
  const layer = shim()
  return layer ? parseStatus(invoke(() => layer.status?.())) : null
}

/**
 * 开启主机。
 *
 * 注意：首次启动要在原生侧生成 RSA 私钥（手机上 0.3–1 秒），这一次调用是**同步阻塞**的。
 *
 * @returns 启动后的状态（失败原因在 status.error）；桥不在或读不到时 null
 */
export const startPhoneHost = (): PhoneHostStatus | null => {
  const layer = shim()
  return layer ? parseStatus(invoke(() => layer.start?.())) : null
}

/**
 * 关闭主机（端口随之释放）。
 * @returns 关闭后的状态；桥不在或读不到时 null
 */
export const stopPhoneHost = (): PhoneHostStatus | null => {
  const layer = shim()
  return layer ? parseStatus(invoke(() => layer.stop?.())) : null
}

/**
 * 改端口；主机在运行时会自动重启（端口被占用等失败原因在返回状态的 error 里）。
 * @param port 1024–65535（非法值原生会拒绝，界面应当先在本地挡一次）
 * @returns 改完后的状态；桥不在或读不到时 null
 */
export const setPhoneHostPort = (port: number): PhoneHostStatus | null => {
  const layer = shim()
  return layer ? parseStatus(invoke(() => layer.setPort?.(port))) : null
}

/**
 * 设主口令（空串 = 清除）。
 *
 * 口令只经桥交给原生（落 SharedPreferences），页面不留存、更不写 localStorage；
 * 原生会拒短于 8 位的口令，并在返回状态的 error 里给出原因。
 *
 * @param token 口令原文
 * @returns 改完后的状态；桥不在或读不到时 null
 */
export const setPhoneHostMasterToken = (token: string): PhoneHostStatus | null => {
  const layer = shim()
  return layer ? parseStatus(invoke(() => layer.setMasterToken?.(token))) : null
}

/**
 * 读当前组。
 * @returns ok 为 false 时 group 为 null；code 与 error 可能都是空串（桥没这个方法）
 */
export const phoneHostGroup = (): PhoneHostGroupResult => {
  const empty: PhoneHostGroupResult = { ok: false, group: null, code: '', error: '' }
  const layer = shim()
  if (!layer) {
    return empty
  }
  const record = asRecord(invoke(() => layer.group?.()))
  if (!record) {
    return empty
  }
  return {
    ok: record.ok === true,
    group: groupOrNull(record.group),
    code: asString(record.code),
    error: asString(record.error),
  }
}

/**
 * 用本机身份建组（第一台设备就是主机）。
 * @param deviceId 本机设备 id（settings 的 syncDeviceId）
 * @param deviceName 本机设备名（settings 的 syncDeviceName）
 * @param groupName 组名，可留空（原生会用默认名）
 * @returns 组、一次性配对码与二维码内容；deviceToken 不往外给
 */
export const createPhoneHostGroup = (
  deviceId: string,
  deviceName: string,
  groupName: string
): PhoneHostCreateGroupResult => {
  const empty: PhoneHostCreateGroupResult = {
    ok: false,
    group: null,
    invite: null,
    certFingerprint: '',
    pair: null,
    code: '',
    error: '',
  }
  const layer = shim()
  if (!layer) {
    return empty
  }
  const record = asRecord(invoke(() => layer.createGroup?.(deviceId, deviceName, groupName)))
  if (!record) {
    return empty
  }
  return {
    ok: record.ok === true,
    group: groupOrNull(record.group),
    invite: inviteOrNull(record.invite),
    certFingerprint: normalizeCertFingerprint(record.certFingerprint),
    // pair 自己会容错：字段变形时给 null，别让一张画不出来的码把「建组成功」变成失败
    pair: parsePair(record.pair),
    code: asString(record.code),
    error: asString(record.error),
  }
}

/**
 * 生成一次性配对码（主机这一侧的动作）。
 * @returns 配对码、证书指纹与二维码内容；组不存在时 code 为 no_group
 */
export const createPhoneHostInvite = (): PhoneHostInviteResult => {
  const empty: PhoneHostInviteResult = {
    ok: false,
    invite: null,
    certFingerprint: '',
    pair: null,
    code: '',
    error: '',
  }
  const layer = shim()
  if (!layer) {
    return empty
  }
  const record = asRecord(invoke(() => layer.invite?.()))
  if (!record) {
    return empty
  }
  return {
    ok: record.ok === true,
    invite: inviteOrNull(record.invite),
    certFingerprint: normalizeCertFingerprint(record.certFingerprint),
    pair: parsePair(record.pair),
    code: asString(record.code),
    error: asString(record.error),
  }
}

// ── 本机数据 ↔ 本机主机（阶段 4 方案 B）────────────────────────────────────
//
// 这两个点是「手机 A 自己的 IndexedDB」与「手机 A 开的主机」之间唯一的那根线：
// 页面把记录交进去（import，逐条 LWW 合并、幂等），再把主机里的全量取回来（export）。
// 不走 HTTP、不碰 TLS pin、也不要设备令牌 —— 请求直接在原生进程里读写 SyncStore。
// 语义与 POST /api/sync + GET /api/state 完全一致（同一份 doImport/doExport），
// 因此合并规则仍然只有 merge.ts / SyncRecords 这一套，这里只做类型与容错。

/**
 * 导入一批记录的结果。
 *
 * 与 /api/sync 的差别只有一处：accepted / rejected / collapsed 直接是平铺的数字
 * （HTTP 那版把它们包在 applied 里），页面这里不需要那层嵌套。
 */
export type PhoneHostImportResult = {
  ok: boolean
  /** 被主机接受（进库或覆盖了更旧的版本）的条数 */
  accepted: number
  /** 被主机拒掉（主机那份更新）的条数 */
  rejected: number
  /** 因为会话墓碑而连带墓碑化的消息条数 */
  collapsed: number
  /** 主机当前记录条数 */
  total: number
  /** includeState 为 true 时带回的「合并后的权威全量」 */
  records: SyncRecord[] | null
  /** 原生给的错误 code（not_running / bad_request / internal …）；成功时空串 */
  code: string
  /** 原生给的中文原因；成功时空串 */
  error: string
}

/** 导出主机全量的结果：records 为 null 表示没拿到（主机没开 / 桥不在） */
export type PhoneHostExportResult = {
  ok: boolean
  records: SyncRecord[] | null
  /** 主机当前记录条数 */
  total: number
  code: string
  error: string
}

/**
 * 校验响应里的 records 数组：逐条走 protocol.ts 的 normalizeRecord。
 *
 * 不写第二份校验：主机侧的 SyncRecords.normalize 与这里必须对「什么是合法记录」
 * 给出同一个答案，否则会出现「一端认为要推、另一端整批拒绝」的僵局。
 *
 * @param value JSON 里的 records 字段
 * @returns 记录列表；缺失或不是数组时 null
 */
const recordsOrNull = (value: unknown): SyncRecord[] | null => {
  if (!Array.isArray(value)) {
    return null
  }
  const records: SyncRecord[] = []
  for (const item of value) {
    const record = normalizeRecord(item)
    if (record) {
      records.push(record)
    }
  }
  return records
}

/**
 * 把页面记录推进主机（逐条 LWW 合并，幂等：同一批推两次第二次全落在 rejected）。
 *
 * @param payload 要推的记录；includeState 为 true 时响应会带回合并后的全量
 * @returns 结果；桥不在 / 主机没开时 ok 为 false（原因在 code/error，不抛异常）
 */
export const phoneHostImportRecords = (
  records: SyncRecord[],
  includeState = true
): PhoneHostImportResult => {
  const empty: PhoneHostImportResult = {
    ok: false,
    accepted: 0,
    rejected: 0,
    collapsed: 0,
    total: 0,
    records: null,
    code: '',
    error: '',
  }
  const layer = shim()
  if (!layer) {
    return empty
  }
  const payload = JSON.stringify({ records, includeState })
  const record = asRecord(invoke(() => layer.importRecords?.(payload)))
  if (!record) {
    return empty
  }
  return {
    ok: record.ok === true,
    accepted: asNumber(record.accepted),
    rejected: asNumber(record.rejected),
    collapsed: asNumber(record.collapsed),
    total: asNumber(record.total),
    records: recordsOrNull(record.records),
    code: asString(record.code),
    error: asString(record.error),
  }
}

/**
 * 把主机里的全量记录（含墓碑）取回页面。
 *
 * @returns 结果；桥不在 / 主机没开时 ok 为 false、records 为 null
 */
export const phoneHostExportState = (): PhoneHostExportResult => {
  const empty: PhoneHostExportResult = { ok: false, records: null, total: 0, code: '', error: '' }
  const layer = shim()
  if (!layer) {
    return empty
  }
  const record = asRecord(invoke(() => layer.exportState?.()))
  if (!record) {
    return empty
  }
  return {
    ok: record.ok === true,
    records: recordsOrNull(record.records),
    total: asNumber(record.total),
    code: asString(record.code),
    error: asString(record.error),
  }
}

/**
 * 把某台设备移出组。
 * @param deviceId 目标设备 id
 * @returns 成功时带回新的组信息；设备不在组里时 code 为 unknown_device
 */
export const revokePhoneHostDevice = (deviceId: string): PhoneHostRevokeResult => {
  const empty: PhoneHostRevokeResult = { ok: false, group: null, code: '', error: '' }
  const layer = shim()
  if (!layer) {
    return empty
  }
  const record = asRecord(invoke(() => layer.revoke?.(deviceId)))
  if (!record) {
    return empty
  }
  return {
    ok: record.ok === true,
    group: groupOrNull(record.group),
    code: asString(record.code),
    error: asString(record.error),
  }
}
