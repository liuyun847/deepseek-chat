import { useEffect } from 'react'
import { create } from 'zustand'
import { listModels } from './api/client.js'
import type { ModelInfo } from './api/types.js'
import { localServiceReady } from './localService.js'
import { DEFAULT_MODEL, useSettings } from './settings.js'

/**
 * 内置兜底模型：没有 API Key 或 GET /models 拉取失败时使用。
 * 只保证默认模型可选，其余以服务端返回的列表为准。
 */
export const BUILTIN_MODELS: ModelInfo[] = [{ id: DEFAULT_MODEL }, { id: 'deepseek-v4-pro' }]

export type ModelListStatus =
  /** 没有 API Key，展示内置列表 */
  | 'builtin'
  /** 正在拉取 */
  | 'loading'
  /** 已拿到服务端列表 */
  | 'ready'
  /** 拉取失败，回退到内置列表 */
  | 'failed'

type ModelListState = {
  status: ModelListStatus
  models: ModelInfo[]
  /** 失败原因原文；由设置面板翻译后展示，语言切换后模板仍会跟着变 */
  error: string | null
}

/** 模型列表在设置面板与对话页控制条各展示一次，放模块级 store 让两处共用同一份结果 */
export const useModelList = create<ModelListState>(() => ({
  status: 'builtin',
  models: BUILTIN_MODELS,
  error: null,
}))

/** 去掉 id 为空的项并按 id 去重，保留服务端给出的顺序与展示名 */
const normalize = (models: ModelInfo[]): ModelInfo[] => {
  const seen = new Set<string>()
  return models.filter((model) => {
    if (seen.has(model.id)) {
      return false
    }
    seen.add(model.id)
    return true
  })
}

/** 拿不到模型上限时用的兜底 max_tokens：服务端在请求不带该字段时非思考模式只给 8192 */
export const DEFAULT_MAX_TOKENS = 32768

/**
 * 一次请求要多少输出 token 的封顶值。
 *
 * max_tokens 含思考 token。模型声明的 max_output_tokens（当前两个模型都是 393216）一次要满额
 * 太激进：既放大了模型无限铺开的可能，也让误发的长请求代价翻倍。64K 足够单轮长回答，
 * 真撞上了还有「继续生成」接着补（见 chat/reply.ts 的 canContinueReply）。
 */
export const MAX_TOKENS_CEILING = 65536

/**
 * 本次请求该带多大的 max_tokens。
 *
 * 请求不带 max_tokens 时服务端非思考模式按 8192 截停，几万字的回答会被无声砍断，所以每次请求
 * 都显式给上限：优先用 GET /models 的 max_output_tokens（模型条目里的原值，已被缓存保留），
 * 再与 MAX_TOKENS_CEILING 取小；模型不在列表里（内置兜底、拉取失败、还没拉回来）时用
 * DEFAULT_MAX_TOKENS。
 *
 * @param model 模型 id
 * @returns 请求里的 max_tokens，恒为正整数，且不超过该模型声明上限
 */
export const requestMaxTokens = (model: string): number => {
  const limit = useModelList.getState().models.find((item) => item.id === model)?.max_output_tokens
  const declared = typeof limit === 'number' && Number.isFinite(limit) && limit > 0 ? limit : null
  return declared === null ? DEFAULT_MAX_TOKENS : Math.min(declared, MAX_TOKENS_CEILING)
}

/** 已成功拉取的 Key；同一个 Key 再打开设置不重复请求 */
let loadedFor: string | null = null
/** 请求序号：Key 变化或手动重试后，旧响应回来时直接丢弃 */
let sequence = 0

/**
 * 拉取可用模型列表。
 *
 * @param apiKey 当前 API Key；为空且不是本机服务托管时保持内置列表，不发请求
 *   （本机服务的 key 在服务端，浏览器没有 key 也能拉列表）
 * @param force 手动重试时忽略缓存
 * @returns 无；状态写入 useModelList，失败时回退内置列表并记录原因
 */
export const loadModels = async (apiKey: string | null, force = false): Promise<void> => {
  if (!apiKey && !(await localServiceReady)) {
    sequence += 1
    loadedFor = null
    useModelList.setState({ status: 'builtin', models: BUILTIN_MODELS, error: null })
    return
  }
  if (!force && loadedFor === apiKey && useModelList.getState().status === 'ready') {
    return
  }
  const id = ++sequence
  useModelList.setState({ status: 'loading' })
  try {
    const models = normalize(await listModels(apiKey ?? ''))
    if (id !== sequence) {
      return
    }
    if (models.length === 0) {
      loadedFor = null
      useModelList.setState({ status: 'failed', models: BUILTIN_MODELS, error: '' })
      return
    }
    loadedFor = apiKey
    useModelList.setState({ status: 'ready', models, error: null })
  } catch (error) {
    if (id !== sequence) {
      return
    }
    loadedFor = null
    useModelList.setState({
      status: 'failed',
      models: BUILTIN_MODELS,
      error: error instanceof Error ? error.message : String(error),
    })
  }
}

/** 模型下拉的一项：值与展示名，设置面板与对话页共用 */
export type ModelChoice = { value: string; label: string }

/**
 * 模型下拉的数据：当前值、选项、拉取状态与失败原因。
 * 设置面板（通用设置）与对话页输入区控制条共用，两处永远显示同一份列表和同一个当前值，
 * 改动只经 `setModel` 写回 `useSettings`，因此不存在两份状态需要互相同步。
 *
 * @returns model 当前模型 id；options 选项（含已选模型的兜底项）；status 列表来源；error 失败原因
 */
export const useModelChoices = (): {
  model: string
  options: ModelChoice[]
  status: ModelListStatus
  error: string | null
} => {
  const apiKey = useSettings((state) => state.apiKey)
  const model = useSettings((state) => state.model)
  const status = useModelList((state) => state.status)
  const models = useModelList((state) => state.models)
  const error = useModelList((state) => state.error)

  // 首次渲染（对话页或设置面板）时拉一次；同一个 Key 由 loadModels 内部缓存，不会重复请求
  useEffect(() => {
    void loadModels(apiKey)
  }, [apiKey])

  const options = models.map((item) => ({ value: item.id, label: item.name || item.id }))
  // 已选模型不在列表里（回退列表、服务端下线）时仍照原样显示，不能悄悄换成别的模型
  if (!options.some((option) => option.value === model)) {
    options.unshift({ value: model, label: model })
  }
  return { model, options, status, error }
}
