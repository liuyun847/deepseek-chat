import { isLocalService } from './localService.js'

/**
 * 链接正文代抓：模型不能声明服务端 read_url 工具时（见 modelCapabilities 的 standard/none 档），
 * 由本机服务的 /tools/fetch 代抓当前提问里的链接，把正文作为请求的一部分交给模型。
 *
 * 只在本机服务托管页面时可用：APK 直连与 file:// 下没有这条路由，直接跳过（不报错）。
 * 抓取失败一律静默跳过 —— 读不到网页不该阻断对话。
 */

/** 一次最多代抓几个链接（再多会把上下文撑爆，收益也低） */
const MAX_URLS = 2
/** 单页正文最多带多少字符 */
const MAX_CHARS_PER_PAGE = 8000
/** 抓取工具的响应形状（与本机服务 local-server/fetch-tool.mjs 对应） */
type FetchToolResult = {
  url: string
  title: string
  markdown: string
  truncated: boolean
}

/** 提问里的 http(s) 链接：去掉常见的尾随标点，按出现顺序去重 */
const URL_PATTERN = /https?:\/\/[^\s<>"'`]+/g

/**
 * 抽取提问里的链接。
 *
 * @param text 用户输入
 * @returns 去重后的链接列表（最多 {@link MAX_URLS} 条）
 */
export const extractUrls = (text: string): string[] => {
  const found: string[] = []
  for (const match of text.matchAll(URL_PATTERN)) {
    const cleaned = match[0].replace(/[.,;:!?)\]}>\u0022']+$/, '')
    if (!cleaned || !/^https?:\/\/[^/]+/i.test(cleaned)) {
      continue
    }
    if (!found.includes(cleaned)) {
      found.push(cleaned)
    }
    if (found.length >= MAX_URLS) {
      break
    }
  }
  return found
}

/**
 * 调本机服务抓一个链接。
 *
 * @param url 目标链接
 * @param signal 中止信号（停止生成时一起取消）
 * @returns 抓取结果；失败返回 null
 */
const fetchOne = async (url: string, signal?: AbortSignal): Promise<FetchToolResult | null> => {
  try {
    const response = await fetch('/tools/fetch?url=' + encodeURIComponent(url), {
      headers: { accept: 'application/json' },
      cache: 'no-store',
      credentials: 'omit',
      ...(signal ? { signal } : {}),
    })
    if (!response.ok) {
      return null
    }
    const body = (await response.json()) as Partial<FetchToolResult> | null
    if (!body || typeof body.markdown !== 'string' || !body.markdown.trim()) {
      return null
    }
    return {
      url: typeof body.url === 'string' ? body.url : url,
      title: typeof body.title === 'string' ? body.title : '',
      markdown: body.markdown,
      truncated: body.truncated === true,
    }
  } catch {
    return null
  }
}

/**
 * 把提问里的链接抓成一段「网页正文」文本，拼进请求。
 *
 * @param text 本轮提问
 * @param signal 中止信号
 * @returns 可直接放进 user 消息的文本；没有链接、抓不到或不在本机服务下时为 undefined
 * @sideeffect 发出 GET /tools/fetch 请求（同源、无凭据）
 */
export const fetchLinkContext = async (
  text: string,
  signal?: AbortSignal
): Promise<string | undefined> => {
  if (!isLocalService()) {
    return undefined
  }
  const urls = extractUrls(text)
  if (urls.length === 0) {
    return undefined
  }
  const pages = await Promise.all(urls.map((url) => fetchOne(url, signal)))
  const sections = pages.flatMap((page) => {
    if (!page) {
      return []
    }
    const head = page.title
      ? '【网页正文：' + page.url + '（' + page.title + '）】'
      : '【网页正文：' + page.url + '】'
    const body =
      page.markdown.length > MAX_CHARS_PER_PAGE
        ? page.markdown.slice(0, MAX_CHARS_PER_PAGE) + '\n…（正文过长，已截断）'
        : page.markdown
    return [head + '\n' + body]
  })
  return sections.length > 0 ? sections.join('\n\n') : undefined
}
