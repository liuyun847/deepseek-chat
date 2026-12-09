import { isLocalService, localServiceReady } from '../localService.js'
import { useChatStore } from '../chat/store.js'
import { useSettings } from '../settings.js'
import { runSync } from './engine.js'
import { localHostReady, runLocalHostSync } from './localHost.js'
import { SyncError } from './api.js'
import type { LastSyncInfo } from './snapshots.js'

/** 本地数据变更后等这么久再同步：连续改动（发消息、改标题、删除）合并成一次 */
const LOCAL_CHANGE_DEBOUNCE_MS = 4000

/** 定时轮询间隔：另一端改了数据，这边最迟这么久能看到 */
const POLL_INTERVAL_MS = 90_000

/** 启动后第一次自动同步的延迟：等本机服务探测与设置读写落地，避免开局就连不上 */
const START_DELAY_MS = 1500

/** 失败后的退避上限：断网/服务没起来时不要每 90 秒都撞一次，但也要能自己恢复 */
const MAX_BACKOFF_MS = 10 * 60_000

let started = false
let debounceTimer: ReturnType<typeof setTimeout> | null = null
let pollTimer: ReturnType<typeof setInterval> | null = null
/** 下一轮最早能跑的时间点（失败退避用） */
let notBefore = 0
/** 上一次失败后的退避步数 */
let failures = 0
/** 同一次同步的重入保护：engine 自己也有 busy 检查，这里先挡一层省掉异常开销 */
let running = false

/**
 * 本机是否已经配过同步。
 *
 * 三条判据任一成立就算配过：有组 token（扫码配对/建组成功）、手填过服务地址、
 * 或者本页由本机服务托管（local-server 反代 /sync/api 时会注入 token，浏览器零配置可用）。
 * 都不成立说明同步压根没配过，这时自动同步无从谈起，也免得未配置时每 90 秒撞一次 401。
 */
const configured = (): boolean => {
  const { syncGroupToken, syncServerUrl } = useSettings.getState()
  return Boolean(syncGroupToken || syncServerUrl || isLocalService())
}

/**
 * 是否是「过一会儿自己就好」的失败。
 *
 * 这类失败不该算进退避步数：流式输出结束、导入完成、上一轮 sync 收尾都只要几秒，
 * 一旦按网络错误退避，用户会看到「刚发完消息，另一端却好几分钟没动静」。
 *
 * @param error engine 抛出的异常
 * @returns 属于暂时状态时 true
 */
const isTransient = (error: unknown): boolean => {
  const key = error instanceof SyncError ? error.key : null
  return (
    key === 'syncErrorBusy' || key === 'syncErrorStreaming' || key === 'syncErrorImporting'
  )
}

/**
 * 跑一次自动同步。
 *
 * 一轮里最多做两件事，**顺序固定、串行**（两条链路写同一份记账，并行会互相覆盖）：
 *   ① 本机主机（阶段 4）：主机开着就把本机数据搬进去、把主机里的变更搬回来；
 *   ② 远端同步（电脑 7788 / 加入了别的手机的组）：原来的 HTTP 链路。
 * 先本机后远端：A 的数据先进自己的主机，B 才可能在下一拍拉到；反过来的话，
 * 本轮远端拉下来的记录要等下一轮才进主机。
 *
 * 静默：任何失败都不弹提示、不抛给调用方，只让 engine / localHost 把结果写进
 * 「上次同步」记账（设置页据此显示时间与原因），符合「不要阻断式报错」的偏好。
 *
 * @param waitForService 是否先等本机服务探测落地（只有启动那一次需要）
 * @sideeffect 通过 engine / localHost 读写本地库、本机主机与远端
 */
const runQuietly = async (waitForService: boolean): Promise<void> => {
  if (running) {
    return
  }
  const host = localHostReady()
  if (!host && !configured()) {
    return
  }
  if (Date.now() < notBefore) {
    return
  }
  running = true
  try {
    if (waitForService) {
      await localServiceReady.catch(() => null)
    }
    let localError: unknown = null
    if (host) {
      // 本机这条链路失败不该连带停掉远端那条（例如主机刚被系统停掉）：
      // 先记下来、继续往下走，两条都跑完再决定要不要退避
      try {
        await runLocalHostSync()
      } catch (error) {
        localError = error
      }
    }
    if (configured()) {
      // 远端失败直接抛出去（下面按 isTransient 决定退避），它比本机那条更需要用户看见
      await runSync()
    }
    if (localError && !isTransient(localError)) {
      throw localError
    }
    failures = 0
    notBefore = 0
  } catch (error) {
    // 静默：原因已在 engine 里写进 last（界面「上次同步」那一行），这里只做退避。
    // 「正在流式输出 / 正在导入 / 上一轮还没结束」这类是**暂时**状态，退避反而会把
    // 自动同步推迟好几分钟（用户刚发完消息就撞上），所以这些不记账、下一轮照常。
    if (!isTransient(error)) {
      failures = Math.min(failures + 1, 4)
      notBefore = Date.now() + Math.min(POLL_INTERVAL_MS * 2 ** failures, MAX_BACKOFF_MS)
    }
  } finally {
    running = false
  }
}

/**
 * 排一次自动同步（防抖）。
 *
 * @param delay 延迟毫秒；0 表示尽快（仍走 setTimeout，避免同步链路里直接 await）
 * @sideeffect 重置正在等待的定时器
 */
const schedule = (delay: number): void => {
  if (debounceTimer != null) {
    clearTimeout(debounceTimer)
  }
  debounceTimer = setTimeout(() => {
    debounceTimer = null
    void runQuietly(false)
  }, delay)
}

/**
 * 启动自动同步。幂等：重复调用（热重载、组件重复挂载）只生效一次。
 *
 * 触发点：启动一次 / 本地聊天数据变更（防抖 4s）/ 每 90s 轮询 / 从后台回到前台。
 *
 * @sideeffect 注册全局定时器与 store 订阅、document 事件监听
 */
export const startAutoSync = (): void => {
  if (started) {
    return
  }
  started = true

  // ① 启动时一次
  setTimeout(() => {
    void runQuietly(true)
  }, START_DELAY_MS)

  // ② 本地数据变更 → 防抖同步
  // store 任何一次 setState 都会通知（含流式增量），靠防抖合并成一次；
  // 同步自己把远端记录写回 store 时也会触发一次，那一轮过去后没有新改动，自然停下。
  useChatStore.subscribe(() => {
    schedule(LOCAL_CHANGE_DEBOUNCE_MS)
  })

  // ③ 定时轮询：拉另一端的改动
  pollTimer = setInterval(() => {
    if (typeof document !== 'undefined' && document.visibilityState === 'hidden') {
      return
    }
    schedule(0)
  }, POLL_INTERVAL_MS)

  // ④ 从后台回到前台：立刻补一次
  if (typeof document !== 'undefined') {
    document.addEventListener('visibilitychange', () => {
      if (document.visibilityState === 'visible') {
        schedule(500)
      }
    })
  }
}

/**
 * 请自动同步「过一会儿就跑一次」（防抖）。
 *
 * 给「刚发生了同步之外的状态变化」用 —— 目前只有一处：设置页刚把本机主机开起来
 * （或者刚建完组）。那两个动作本身不改聊天数据，等不到 store 变更那个触发点，
 * 而 90 秒轮询又太慢：用户点完「开启主机」就想让别的手机看到东西。
 *
 * @param delay 延迟毫秒（0 表示尽快，仍走 setTimeout，不在调用栈里直接 await）
 * @sideeffect 重置正在等待的定时器
 */
export const requestAutoSync = (delay = 0): void => {
  schedule(delay)
}

/**
 * 停掉自动同步（只给测试与「退出登录/离开群组」用，正常流程不需要）。
 *
 * @sideeffect 清定时器并允许再次 startAutoSync
 */
export const stopAutoSync = (): void => {
  started = false
  if (debounceTimer != null) {
    clearTimeout(debounceTimer)
    debounceTimer = null
  }
  if (pollTimer != null) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

/** 最近一次自动同步的结果（调试/测试用，界面读 useSync.last） */
export const lastAutoSync = (): LastSyncInfo | null => null
