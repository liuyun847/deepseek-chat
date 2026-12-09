import { DEFAULT_SEARCH_ENDPOINT, useSettings } from './settings.js'

/**
 * 第三方搜索（Tavily 协议的 `POST {endpoint}/search`），供「服务端拒答后自动重试」使用。
 *
 * 为什么不用模型自带的服务端搜索：拒答后重试的要求就是「走第三方搜索而非模型自带搜索」，
 * 所以重试那一轮请求会显式关掉服务端搜索工具（见 services/chat/store.ts 的 retryRefusedWithSearch）。
 *
 * 参数口径照抄 DSH 里的现役实现（`~/.dsh/profiles/desktop/plugins/dsh-web-search-uapi/lib/index.js`，
 * 见 .dsh/.project/deepseek-chat-拒答处理/REFUSAL.md §3）：
 * `search_depth: basic`、`include_answer/include_raw_content: false`、`include_published_date: true`，
 * 摘要压成单行并截断到 500 字符 —— 只多带日期、不多付正文的上下文税。
 */

/** 一次重试的搜索结果上限：够模型看出方向，又不至于把上下文塞满 */
export const SEARCH_MAX_RESULTS = 5

/** 单条摘要的最大字符数，与 DSH 的 tavilySnippetMaxChars 默认值一致 */
const SNIPPET_MAX_CHARS = 500

export type SearchSource = {
  title: string
  url: string
  /** 单行摘要，可能为空串（结果只给了标题与链接） */
  snippet: string
}

export type ThirdPartySearchConfig = { endpoint: string; apiKey: string }

/**
 * 当前生效的第三方搜索配置。
 *
 * key 的解析顺序是「设置里手填 → 构建期内置」，两者在 settings.ts 里已经合并成一个字段；
 * 没有任何 key 时视为未配置，调用方据此静默跳过重试。
 *
 * @returns 归一化后的 endpoint 与 key；未配置时为 null
 */
export const getSearchConfig = (): ThirdPartySearchConfig | null => {
  const { searchRetryEndpoint, searchRetryApiKey } = useSettings.getState()
  const apiKey = searchRetryApiKey?.trim() ?? ''
  const endpoint = (searchRetryEndpoint.trim() || DEFAULT_SEARCH_ENDPOINT).replace(/\/+$/, '')
  return apiKey && endpoint ? { endpoint, apiKey } : null
}

/** 是否已配置第三方搜索（决定设置页要不要提示「先填 key」） */
export const isThirdPartySearchConfigured = (): boolean => getSearchConfig() !== null

const toSnippet = (content: unknown): string =>
  typeof content === 'string' ? content.replace(/\s+/g, ' ').trim().slice(0, SNIPPET_MAX_CHARS) : ''

/**
 * 请求一次第三方搜索。
 *
 * 不做重试、不做回退：调用方（拒答重试）要求失败静默，重试与回退只会拖长等待、
 * 并在用户没同意的情况下多花额度。
 *
 * @param query 搜索词（本轮用户提问）
 * @param signal 中止信号，与「停止生成」联动
 * @returns 去重后的结果；无结果时为空数组
 * @throws 网络失败、非 2xx、响应体不可解析时抛出，由调用方吞掉
 */
export const searchThirdParty = async (
  query: string,
  signal?: AbortSignal
): Promise<SearchSource[]> => {
  const config = getSearchConfig()
  const text = query.trim()
  if (!config || !text) {
    return []
  }
  const response = await fetch(`${config.endpoint}/search`, {
    method: 'POST',
    headers: {
      authorization: `Bearer ${config.apiKey}`,
      'content-type': 'application/json',
      accept: 'application/json',
    },
    body: JSON.stringify({
      query: text,
      search_depth: 'basic',
      include_answer: false,
      include_raw_content: false,
      include_published_date: true,
      max_results: SEARCH_MAX_RESULTS,
    }),
    ...(signal ? { signal } : {}),
  })
  if (!response.ok) {
    throw new Error(`Third-party search failed (HTTP ${response.status})`)
  }
  const body = (await response.json()) as { results?: unknown }
  if (!Array.isArray(body.results)) {
    return []
  }
  const seen = new Set<string>()
  const sources: SearchSource[] = []
  for (const item of body.results) {
    const url = typeof (item as { url?: unknown }).url === 'string' ? (item as { url: string }).url : ''
    if (!url || seen.has(url)) {
      continue
    }
    seen.add(url)
    const title = (item as { title?: unknown }).title
    sources.push({
      title: typeof title === 'string' && title.trim() ? title.trim() : url,
      url,
      snippet: toSnippet((item as { content?: unknown }).content),
    })
  }
  return sources
}

/**
 * 把搜索结果拼成本轮的附加上下文（拼在本轮提问之后，不进会话记录）。
 *
 * 明确写出「以下内容是第三方搜索返回的网页摘要，不是模型生成」：否则模型容易把它当成
 * 用户说的话复述，用户也看不出这段内容从哪来。
 *
 * @param sources 搜索结果
 * @returns 可直接作为请求附加文本的字符串；无结果时为空串
 */
export const formatSearchContext = (sources: SearchSource[]): string => {
  if (sources.length === 0) {
    return ''
  }
  const items = sources.map((source, index) => {
    const head = `${index + 1}. ${source.title} — ${source.url}`
    return source.snippet ? `${head}\n   ${source.snippet}` : head
  })
  return [
    '（背景补充：上一轮回答被服务端拒答。以下是第三方搜索工具返回的网页摘要，不是模型生成的内容，' +
      '仅供参考；引用时请给出对应链接，无法核实的部分请明确说明。）',
    ...items,
  ].join('\n')
}
