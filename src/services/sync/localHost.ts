/**
 * 手机当主机：本机 IndexedDB ↔ 本机主机（阶段 4 方案 B）。
 *
 * 要解决的问题
 * ============
 * 「手机 A 当主机」这条链路原先只有半截：B 把自己记录推上 A 的主机是通的，但
 *   ① A 自己的聊天记录从不进主机（于是 B 拉下来是 0 条）；
 *   ② 主机里 B 推上来的记录从不回 A 的界面（于是 A 看不见 B 的会话）。
 * 这个模块就是缺的那根线，两端都是显式动作：
 *
 *   A 的页面 ──phoneHostExportState()──► 主机里的全量（内存 map + sync-data.json）
 *            ◄──phoneHostImportRecords(要推的批次)── 合并后的权威全量
 *
 * 为什么是「原生直写 SyncStore」而不是「页面当自己主机的客户端」
 * ==========================================================
 * 后者要把设备令牌搬进 JS、还要把证书 pin 钉成自己那张（于是本机再也不能连电脑 7788）。
 * 现在这条路径**不碰 TLS、不碰令牌**：页面把记录交给原生，原生用与 /api/sync 完全
 * 同一套规则（SyncRecords / merge.ts）合并。失败模式也只有两个显式返回值。
 *
 * 合并规则不新写一份
 * ================
 * buildLocalRecords / planMerge / collapseDeletedSessions / selectPulledRecords /
 * applyPulledRecords / recordsToSnapshots 全部来自 merge.ts —— 与 engine.runSync 是
 * **同一份**代码，连顺序都一样（拉全量 → 逐条合并 → 推本地胜出的 → 落地远端胜出的）。
 * 这里只把 HTTP 的 fetchState/pushRecords 换成两个桥调用。
 *
 * 「自己推给自己」为什么会重复，以及为什么不会
 * ========================================
 * 主机按 kind:id 主键存记录，合并是对每条记录比 LWW（updatedAt 大者胜、撞车时 device 字典序）。
 * 所以 A 推上来的记录进主机之后，下一轮 A 再推同一条 → updatedAt 不比主机里那份新 →
 * 落在 rejected 里，库里的条数不变。A 拉回来落地时写回「记账」（chat-demo-sync/records，
 * 每条记录的 updatedAt+内容指纹），下一次 buildLocalRecords 看到指纹相同就沿用同一个
 * updatedAt，于是也不会被当成「本地新改动」反复推。删除靠墓碑（deletedAt 也参与比较），
 * 因此删除同样只发生一次、且不会被旧数据复活。
 *
 * 边界（两个方案都绕不过）
 * ====================
 * 页面不在前台（WebView 被系统回收 / 应用被划掉）时不会推。此时主机里仍是上一轮的数据，
 * 重新打开页面后第一轮同步会把期间的改动补齐 —— 不是丢数据，只是延迟。
 */
import * as db from '../chat/db.js'
import { flushChatStorage, reloadChatFromStorage, useChatStore } from '../chat/store.js'
import { useSettings } from '../settings.js'
import { SyncError } from './api.js'
import { useSync } from './engine.js'
import {
  applyPulledRecords,
  buildLocalRecords,
  collapseDeletedSessions,
  planMerge,
  recordsToSnapshots,
  selectPulledRecords,
} from './merge.js'
import { applyPulledLocalRecords, readLocalSyncExtras } from './local.js'
import {
  phoneHostAvailable,
  phoneHostExportState,
  phoneHostImportRecords,
  phoneHostStatus,
} from './phoneHost.js'
import { MAX_SYNC_BYTES, recordKey, type SyncRecord } from './protocol.js'
import { loadSnapshots, saveLastSync, saveSnapshots, type LastSyncInfo } from './snapshots.js'

/**
 * 一次桥调用的记录条数上限。
 *
 * 为什么分批：@JavascriptInterface 每传一个字符串都要过一次 JNI（WebView 的 Java 桥），
 * 一次几十 MB 的字符串会明显卡住 JS 线程；分批后每批都在百 KB 级，并且**每批都是幂等的**
 * （LWW 合并），中途失败重来一遍也不会写坏。
 */
const IMPORT_CHUNK = 250

/** 一次桥调用的体积上限：条数少但每条很大（长对话）时由它兜住 */
const IMPORT_BYTES = 512 * 1024

/** 估算推送体积（与服务端 32 MB 的上限同一个判据，提前拦住必然 413 的请求） */
const estimatedBytes = (records: SyncRecord[]): number => JSON.stringify(records).length

/**
 * 按「条数 + 体积」双上限切批。
 *
 * 两条都必要：只按条数切时，250 条长消息能有几 MB（桥调用会卡）；
 * 只按体积切时，几千条墓碑那样的短记录会被切成上万个碎片（每片一次 JNI 调用）。
 *
 * @param records 要推的记录
 * @returns 批次列表（顺序不变；空输入返回空数组）
 */
const chunkRecords = (records: SyncRecord[]): SyncRecord[][] => {
  const chunks: SyncRecord[][] = []
  let current: SyncRecord[] = []
  let bytes = 0
  for (const record of records) {
    const size = estimatedBytes([record])
    if (current.length > 0 && (current.length >= IMPORT_CHUNK || bytes + size > IMPORT_BYTES)) {
      chunks.push(current)
      current = []
      bytes = 0
    }
    current.push(record)
    bytes += size
  }
  if (current.length > 0) {
    chunks.push(current)
  }
  return chunks
}

/**
 * 把桥返回的失败折成 SyncError。
 * @param result 桥结果（带 code 与 error）
 * @returns 带原生原文的 SyncError（界面显示 detail，key 决定标题那句）
 */
const hostError = (result: { code: string; error: string }): SyncError =>
  new SyncError('syncErrorHost', result.error || result.code || '')

/**
 * 本机是否正在当主机（自动同步据此决定要不要跑这条链路）。
 *
 * @returns true = 主机在监听（工作线程里也能安全调用：桥调用是同步的）
 */
export const localHostReady = (): boolean =>
  phoneHostAvailable() && phoneHostStatus()?.running === true

/**
 * 跑一次「本机 IndexedDB ↔ 本机主机」的双向同步。
 *
 * 失败会写进 last 并抛出 SyncError（界面按 key 翻译提示）；不吞异常，调用方决定怎么显示。
 *
 * @returns 本次结果（与 HTTP 同步同一个记账结构，设置页「上次同步」直接显示）
 * @throws SyncError 主机没开、正在流式输出、正在导入、数据超限、桥调用失败
 * @sideeffect 读写 IndexedDB（会话）、localStorage（设置/提示词）、同步记账库与桥
 */
export const runLocalHostSync = async (): Promise<LastSyncInfo> => {
  if (useSync.getState().busy) {
    throw new SyncError('syncErrorBusy')
  }
  const chat = useChatStore.getState()
  if (chat.importingHistory) {
    throw new SyncError('syncErrorImporting')
  }
  if (Object.keys(chat.streaming).length > 0) {
    throw new SyncError('syncErrorStreaming')
  }
  const status = phoneHostStatus()
  if (!status || !status.running) {
    // 这条链路的前提就是「主机在自己进程里开着」，没开就没有可搬的东西
    throw new SyncError('hostErrorNotRunning')
  }
  useSync.setState({ busy: 'sync' })
  const at = Date.now()
  // 本机主机没有 URL：记账里写一个能看懂的标记即可（界面不渲染 server 字段）
  const server = 'phone-host'
  try {
    // 界面改的是内存缓存，同步读的是 IndexedDB，先落盘（与 engine.runSync 同序）
    await flushChatStorage()
    const { syncDeviceId: device } = useSettings.getState()
    const sessions = await db.loadAllSessions()
    const snapshots = await loadSnapshots()
    const built = buildLocalRecords({
      sessions,
      snapshots,
      device,
      now: Date.now(),
      ...readLocalSyncExtras(),
    })

    // ① 先拿主机的全量：合并计划要按它算「谁更新」，这是 merge.ts 的输入
    const exported = phoneHostExportState()
    if (!exported.ok || exported.records === null) {
      throw hostError(exported)
    }
    if (estimatedBytes(exported.records) > MAX_SYNC_BYTES) {
      throw new SyncError('syncErrorTooLarge')
    }
    const remote = new Map(
      exported.records.map((record) => [recordKey(record.kind, record.id), record])
    )
    const plan = planMerge(built.records, remote)
    if (estimatedBytes(plan.push) > MAX_SYNC_BYTES) {
      throw new SyncError('syncErrorTooLarge')
    }

    // ② 推本地胜出的那部分。分批推与一次推等价（合并逐条 LWW、重推幂等），
    //    最后一批带 includeState，拿回「合并后的权威全量」—— 与 engine 里
    //    pushRecords 返回 result.records 的作用完全一样。
    const batches = chunkRecords(plan.push)
    let authoritative: SyncRecord[] | null = batches.length === 0 ? exported.records : null
    for (let index = 0; index < batches.length; index += 1) {
      const chunk = batches[index]
      const last = index === batches.length - 1
      const result = phoneHostImportRecords(chunk, last)
      if (!result.ok) {
        throw hostError(result)
      }
      if (last) {
        if (result.records === null) {
          // includeState=true 却没回全量 = 桥/原生版本不匹配，宁可报错也别留下半份状态
          throw new SyncError('syncErrorHost', '主机没有回传合并后的全量')
        }
        authoritative = result.records
      }
    }
    if (authoritative === null) {
      throw new SyncError('syncErrorHost', '')
    }

    const finalRecords = new Map(
      authoritative.map((record) => [recordKey(record.kind, record.id), record])
    )
    for (const [key, record] of built.records) {
      // 理论上主机一定收了刚推的那些（它们都比主机那份新），兜底防止一次异常把本地记录丢了
      if (!finalRecords.has(key)) {
        finalRecords.set(key, record)
      }
    }
    collapseDeletedSessions(finalRecords)

    const pulled = selectPulledRecords(finalRecords, built.records)
    const applied = applyPulledRecords(sessions, pulled)
    for (const session of applied.upserts) {
      await db.saveSession(session)
    }
    for (const id of applied.removed) {
      await db.deleteSession(id)
    }
    // 非会话记录（设置 / 提示词 / 选中项）落到 localStorage，并让两个 store 立刻反映
    applyPulledLocalRecords(pulled)
    await saveSnapshots(recordsToSnapshots(finalRecords.values()))
    if (applied.upserts.length > 0 || applied.removed.length > 0) {
      await reloadChatFromStorage()
    }

    const info: LastSyncInfo = {
      at,
      ok: true,
      pushed: plan.push.length,
      pulled: pulled.length,
      applied: applied.upserts.length + applied.removed.length,
      server,
    }
    await saveLastSync(info)
    useSync.setState({ last: info })
    return info
  } catch (error) {
    const info: LastSyncInfo = {
      at,
      ok: false,
      pushed: 0,
      pulled: 0,
      applied: 0,
      server,
      reason: error instanceof SyncError ? error.key : 'syncErrorUnknown',
      message:
        error instanceof SyncError
          ? error.detail
          : error instanceof Error
            ? error.message
            : String(error),
    }
    await saveLastSync(info).catch(() => undefined)
    useSync.setState({ last: info })
    throw error instanceof SyncError ? error : new SyncError('syncErrorUnknown', info.message)
  } finally {
    useSync.setState({ busy: null })
  }
}
