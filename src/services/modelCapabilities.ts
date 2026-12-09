import { create } from 'zustand'
import { ApiError } from './api/client.js'

/**
 * 模型对「服务端扩展」的支持情况，本地按模型记一份。
 *
 * 本应用在请求里额外声明三类服务端能力：服务端工具（`deepseek_web_search` 与始终声明的
 * `deepseek_read_url`）、自动生成会话标题（`title`）、`latest_reminder` 提醒角色。
 * `GET /models` 不返回这三项能力，服务端在**不支持时**才用 400 说明，文案形如
 * 「The server-side tool calls (...) and the title generation feature are unavailable for model
 * deepseek-v4-pro. Please use deepseek-flash instead.」。所以能力只能「用一次、记一次」：
 * 收到这种 400 就记下该模型缺哪几项，之后发送前查表直接不发，用户看不到红字。
 *
 * 表只存本机（不参与多端同步）：它描述的是「这台设备上一次问服务端时得到的事实」，
 * 换一个 API Key 或服务端补齐能力后都会过期，所以提供 clearServerCapabilities 让用户重试。
 */

/** 请求里可以被服务端拒绝的扩展能力，与 CreateMessageRequest 的可选字段一一对应 */
export type ServerFeature =
  /**
   * standardTools：DeepSeek 扩展工具（deepseek_web_search / deepseek_read_url）被拒，
   * 但 Anthropic 标准搜索工具 web_search_20250305 仍可用 —— 联网照旧，只是换工具类型。
   */
  | 'standardTools'
  /** tools：连标准搜索工具也不可用，本轮根本不联网（灰色开关 + 淡提示） */
  | 'tools'
  /** title：自动生成会话标题 */
  | 'title'
  /** latestReminder：时间/位置提醒角色 */
  | 'latestReminder'

/** 能力表存放的 localStorage 键；值形如 {"deepseek-v4-pro":["standardTools","title"]} */
const STORAGE_KEY = 'chat-demo:model-capabilities'

const FEATURES: readonly ServerFeature[] = ['standardTools', 'tools', 'title', 'latestReminder']

/**
 * 服务端 400 文案与能力的对应关系。
 * 工具与标题共用一句文案（即使只声明了其中一项也这么写），所以一次可能记下两项。
 * 注意「服务端工具被拒」先记 standardTools（降级换工具），下一轮仍被拒才记 tools（彻底关闭）。
 */
const FEATURE_PATTERNS: ReadonlyArray<readonly [ServerFeature, RegExp]> = [
  ['standardTools', /server-side tool calls/i],
  ['title', /title generation feature/i],
  ['latestReminder', /latest_reminder message/i],
]

/** 模型可用的服务端工具档位：扩展工具 / 只标准搜索工具 / 都不用 */
export type ToolFlavor = 'deepseek' | 'standard' | 'none'

/** 文案里的模型 id：「unavailable for model deepseek-v4-pro.」 */
const MODEL_PATTERN = /unavailable for model ([^\s.,;]+)/i

const isServerFeature = (value: unknown): value is ServerFeature =>
  typeof value === 'string' && (FEATURES as readonly string[]).includes(value)

/**
 * 从 localStorage 读出能力表。
 *
 * @returns 模型 id → 已知不支持的能力；格式不对的条目直接丢弃（损坏的存储不该让联网永远不可用）
 */
const readCapabilities = (): Record<string, ServerFeature[]> => {
  try {
    const parsed: unknown = JSON.parse(localStorage.getItem(STORAGE_KEY) ?? 'null')
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
      return {}
    }
    const table: Record<string, ServerFeature[]> = {}
    for (const [model, value] of Object.entries(parsed as Record<string, unknown>)) {
      if (!model || !Array.isArray(value)) {
        continue
      }
      // 旧版本把「扩展工具被拒」直接记成 tools（等于关联网）：升级后按 standardTools 处理，
      // 这样已经学过能力的设备也能自动换到标准搜索工具，不必让用户点开关重探。
      const features = value
        .map((feature) => (feature === 'tools' ? 'standardTools' : feature))
        .filter(isServerFeature)
      if (features.length > 0) {
        table[model] = [...new Set(features)]
      }
    }
    return table
  } catch {
    return {}
  }
}

const writeCapabilities = (table: Record<string, ServerFeature[]>): void => {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(table))
  } catch {
    // 存储不可用时只在内存里生效：本次会话仍然不会重复踩同一个 400
  }
}

type CapabilityState = {
  /** 模型 id → 已知不支持的能力；不在表里的模型视为全部支持 */
  unsupported: Record<string, ServerFeature[]>
}

export const useModelCapabilities = create<CapabilityState>(() => ({
  unsupported: readCapabilities(),
}))

/**
 * 该模型是否支持某项服务端能力（非 React 场景，如发送前组装请求）。
 *
 * @param model 模型 id
 * @param feature 能力项
 * @returns 表里没记过时为 true（乐观：没证据就按支持处理）
 */
export const isServerFeatureSupported = (model: string, feature: ServerFeature): boolean =>
  !(useModelCapabilities.getState().unsupported[model] ?? []).includes(feature)

/**
 * 订阅版：界面据此置灰开关，模型切换后会自动重算。
 *
 * @param model 模型 id
 * @param feature 能力项
 * @returns 是否支持
 */
export const useServerFeatureSupported = (model: string, feature: ServerFeature): boolean =>
  useModelCapabilities((state) => !(state.unsupported[model] ?? []).includes(feature))

/** 从能力表算档位（store 订阅版与普通函数共用同一套判定） */
const flavorOf = (unsupported: ServerFeature[] | undefined): ToolFlavor => {
  if ((unsupported ?? []).includes('tools')) {
    return 'none'
  }
  return (unsupported ?? []).includes('standardTools') ? 'standard' : 'deepseek'
}

/**
 * 该模型的联网档位（非 React 场景，如发送前组装请求）。
 *
 * @param model 模型 id
 * @returns deepseek：扩展工具；standard：只标准搜索工具；none：不联网
 */
export const toolFlavor = (model: string): ToolFlavor =>
  flavorOf(useModelCapabilities.getState().unsupported[model])

/**
 * 订阅版档位：模型切换或能力表更新后自动重算，界面据此决定开关是否置灰。
 *
 * @param model 模型 id
 * @returns 联网档位
 */
export const useToolFlavor = (model: string): ToolFlavor =>
  useModelCapabilities((state) => flavorOf(state.unsupported[model]))

/**
 * 记下「该模型不支持这几项」，并落盘。
 *
 * @param model 模型 id（服务端文案里给出的那个）
 * @param features 本次被拒绝的能力
 * @sideeffect 写 localStorage 并更新 store；已记过的项不会重复追加
 */
export const markServerFeaturesUnsupported = (
  model: string,
  features: readonly ServerFeature[]
): void => {
  if (!model || features.length === 0) {
    return
  }
  const current = useModelCapabilities.getState().unsupported
  const known = current[model] ?? []
  const merged = [...known, ...features.filter((feature) => !known.includes(feature))]
  if (merged.length === known.length) {
    return
  }
  const next = { ...current, [model]: merged }
  writeCapabilities(next)
  useModelCapabilities.setState({ unsupported: next })
}

/**
 * 忘记该模型的记录：用户主动重试联网时调用，让下一次发送重新探一次服务端。
 *
 * @param model 模型 id
 * @sideeffect 写 localStorage 并更新 store；没有记录时什么也不做
 */
export const clearServerCapabilities = (model: string): void => {
  const current = useModelCapabilities.getState().unsupported
  if (!current[model]) {
    return
  }
  const next = Object.fromEntries(Object.entries(current).filter(([key]) => key !== model))
  writeCapabilities(next)
  useModelCapabilities.setState({ unsupported: next })
}

/** 从服务端 400 里解析出的能力缺口 */
export type ServerCapabilityError = {
  /** 文案点名的模型；取不到时为 null，由调用方用本次请求的模型兜底 */
  model: string | null
  features: ServerFeature[]
}

/**
 * 识别「服务端扩展能力不可用」这类 400。
 *
 * 只在文案能对上时返回结果，其余 400（余额、参数、附件失效等）不受影响。
 *
 * @param error 请求失败的原因（通常是 ApiError）
 * @returns 命中的模型与能力项；不是这类错误时返回 null
 */
export const getServerCapabilityError = (error: unknown): ServerCapabilityError | null => {
  if (!(error instanceof ApiError) || (error.status !== undefined && error.status !== 400)) {
    return null
  }
  const features = FEATURE_PATTERNS.filter(([, pattern]) => pattern.test(error.message)).map(
    ([feature]) => feature
  )
  if (features.length === 0) {
    return null
  }
  return { model: MODEL_PATTERN.exec(error.message)?.[1] ?? null, features }
}
