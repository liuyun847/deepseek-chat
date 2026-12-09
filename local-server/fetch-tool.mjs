/**
 * 匿名网页抓取（`/tools/fetch`）：把 URL 抓成 Markdown 正文，供不能声明服务端
 * read_url 工具的模型"读链接"用（见 README「读链接」一节）。
 *
 * 行为对齐 DSH 的 dsh-web-fetch-http：只 GET、只跟随同源重定向、URL/体积/超时/字符集
 * 都有上限、不带任何凭据与 cookie；差异是这里没有引入 turndown，HTML→Markdown 用本文件
 * 内的最小实现（标题/段落/列表/引用/代码/表格/链接/强调），保持本目录"零第三方依赖"。
 *
 * SSRF 防护是本模块的头等约束：只允许 http/https，拒绝回环、私有网段、链路本地与云元数据
 * 地址（127.0.0.0/8、10/8、172.16/12、192.168/16、169.254/16、::1、fc00::/7、fe80::/10 等），
 * 并在域名解析后复查 IP，重定向每一跳都重新校验。
 */
import { lookup as dnsLookup } from 'node:dns/promises'
import { isIP } from 'node:net'

/** 抓取上限：与 DSH 的本地抓取 provider 同量级，够读正文又不至于把内存吃满 */
export const FETCH_LIMITS = {
  /** URL 最大长度（字符） */
  maxUrlLength: 2048,
  /** 最多跟随的（同源）重定向次数 */
  maxRedirects: 3,
  /** 响应体最大字节数，超出即截断 */
  maxBytes: 4 * 1024 * 1024,
  /** 正文最大字符数，超出即截断 */
  maxChars: 100_000,
  /** 单次抓取超时（毫秒） */
  timeoutMs: 10_000,
}

/** 代码块围栏；写成常量避免在字符串里转义反引号 */
const FENCE = '```'

/** 抓取失败的错误类型：status 直接用作 HTTP 状态码，code 供前端/测试判别 */
export class FetchToolError extends Error {
  /**
   * @param {string} code 机器可读错误码（snake_case）
   * @param {string} message 中文说明（会原样回给调用方）
   * @param {number} [status] HTTP 状态码
   */
  constructor(code, message, status = 400) {
    super(message)
    this.name = 'FetchToolError'
    this.code = code
    this.status = status
  }
}

/** 解析前就能判定拒绝的主机名 */
const BLOCKED_HOSTNAMES = new Set([
  'localhost',
  'localhost.localdomain',
  'metadata',
  'metadata.google.internal',
  'instance-data',
])

/**
 * 判断一个 IP 是否属于"不可访问"的网段（回环、私有、链路本地、组播、保留、云元数据）。
 *
 * @param {string} ip IPv4 或 IPv6 字面量
 * @returns {boolean} 不可访问为 true（调用方据此拒绝）
 */
export const isBlockedIp = (ip) => {
  const family = isIP(String(ip))
  if (family === 4) {
    const parts = String(ip)
      .split('.')
      .map((part) => Number(part))
    if (
      parts.length !== 4 ||
      parts.some((part) => !Number.isInteger(part) || part < 0 || part > 255)
    ) {
      return true
    }
    const [a, b] = parts
    if (a === 0 || a === 10 || a === 127) {
      return true
    }
    if (a === 169 && b === 254) {
      return true
    } // 链路本地，含 169.254.169.254 元数据
    if (a === 172 && b >= 16 && b <= 31) {
      return true
    }
    if (a === 192 && b === 168) {
      return true
    }
    if (a === 100 && b >= 64 && b <= 127) {
      return true
    } // CGNAT
    if (a === 198 && (b === 18 || b === 19)) {
      return true
    } // 基准测试网段
    if (a >= 224) {
      return true
    } // 组播 + 保留 + 广播
    return false
  }
  if (family === 6) {
    const value = String(ip).toLowerCase()
    if (value === '::' || value === '::1') {
      return true
    }
    const mapped = /^::ffff:(\d+\.\d+\.\d+\.\d+)$/.exec(value)
    if (mapped) {
      return isBlockedIp(mapped[1])
    } // IPv4 映射地址按内层判断
    if (/^f[cd][0-9a-f]{2}:/.test(value)) {
      return true
    } // fc00::/7 唯一本地
    if (/^fe[89ab][0-9a-f]:/.test(value)) {
      return true
    } // fe80::/10 链路本地
    if (value.startsWith('ff')) {
      return true
    } // 组播
    return false
  }
  return true
}

/**
 * 校验并解析待抓取的 URL：只允许 http/https、不允许内嵌凭据、长度受限、
 * 主机名不能是明确的黑名单或 IP 字面量的私有地址。
 *
 * 域名解析成 IP 之后的复查由 assertPublicHost 负责（两段分开，便于单测）。
 *
 * @param {string} raw 用户/模型给出的 URL
 * @returns {URL} 解析后的 URL
 * @throws {FetchToolError} URL 非法或被拒绝
 */
export const assertFetchableUrl = (raw) => {
  const text = typeof raw === 'string' ? raw.trim() : ''
  if (!text) {
    throw new FetchToolError('invalid_url', '缺少 url 参数')
  }
  if (text.length > FETCH_LIMITS.maxUrlLength) {
    throw new FetchToolError('invalid_url', 'URL 超过 ' + FETCH_LIMITS.maxUrlLength + ' 字符上限')
  }
  let url
  try {
    url = new URL(text)
  } catch {
    throw new FetchToolError('invalid_url', '不是合法的 URL：' + text)
  }
  if (url.protocol !== 'http:' && url.protocol !== 'https:') {
    throw new FetchToolError('invalid_url', '只支持 http/https，收到 ' + url.protocol)
  }
  if (url.username || url.password) {
    throw new FetchToolError('blocked_url', 'URL 里不允许带账号密码')
  }
  const host = url.hostname.toLowerCase().replace(/^\[|\]$/g, '')
  if (!host) {
    throw new FetchToolError('invalid_url', 'URL 缺少主机名')
  }
  if (BLOCKED_HOSTNAMES.has(host) || host.endsWith('.localhost')) {
    throw new FetchToolError('blocked_url', '拒绝访问本机/内网地址：' + host)
  }
  if (isIP(host) !== 0 && isBlockedIp(host)) {
    throw new FetchToolError('blocked_url', '拒绝访问本机/内网地址：' + host)
  }
  return url
}

/** 默认解析器：@returns {Promise<{ address: string }[]>} 该主机的全部地址 */
const defaultResolve = async (host) => {
  const entries = await dnsLookup(host, { all: true, verbatim: true })
  return entries.map((entry) => ({ address: entry.address }))
}

/**
 * 解析主机名并确认它指向公网地址（防 DNS 指向内网、含元数据地址）。
 *
 * @param {URL} url 已通过 assertFetchableUrl 的 URL
 * @param {(host: string) => Promise<{ address: string }[]>} [resolve] 注入的解析器（测试用）
 * @returns {Promise<void>} 解析到任意一个内网地址即抛错
 * @throws {FetchToolError} 解析失败或指向内网
 */
export const assertPublicHost = async (url, resolve = defaultResolve) => {
  const host = url.hostname.replace(/^\[|\]$/g, '')
  if (isIP(host) !== 0) {
    return
  }
  let addresses
  try {
    addresses = await resolve(host)
  } catch {
    throw new FetchToolError('host_unresolved', '无法解析主机名：' + host, 502)
  }
  if (!Array.isArray(addresses) || addresses.length === 0) {
    throw new FetchToolError('host_unresolved', '无法解析主机名：' + host, 502)
  }
  for (const entry of addresses) {
    const address = typeof entry === 'string' ? entry : entry && entry.address
    if (typeof address !== 'string' || isBlockedIp(address)) {
      throw new FetchToolError(
        'blocked_url',
        '拒绝访问本机/内网地址：' + host + ' → ' + String(address)
      )
    }
  }
}

/** 命名实体表：只覆盖正文里常见的那些，其余走数字实体 */
const NAMED_ENTITIES = {
  amp: '&',
  lt: '<',
  gt: '>',
  quot: '"',
  apos: "'",
  nbsp: ' ',
  copy: '©',
  reg: '®',
  trade: '™',
  hellip: '…',
  mdash: '—',
  ndash: '–',
  laquo: '«',
  raquo: '»',
  middot: '·',
}

/**
 * 解码 HTML 实体（命名与数字）。
 *
 * @param {string} text 含实体的文本
 * @returns {string} 解码后的文本
 */
export const decodeEntities = (text) =>
  String(text).replace(/&(#x?[0-9a-fA-F]+|[a-zA-Z][a-zA-Z0-9]*);/g, (match, body) => {
    if (body.startsWith('#x') || body.startsWith('#X')) {
      const code = Number.parseInt(body.slice(2), 16)
      return Number.isFinite(code) ? String.fromCodePoint(Math.min(code, 0x10ffff)) : match
    }
    if (body.startsWith('#')) {
      const code = Number.parseInt(body.slice(1), 10)
      return Number.isFinite(code) ? String.fromCodePoint(Math.min(code, 0x10ffff)) : match
    }
    const named = NAMED_ENTITIES[body.toLowerCase()]
    return named === undefined ? match : named
  })

/**
 * 去掉标签但保留文字（用于标题、表格单元格等行内位置）。
 *
 * @param {string} html 一段 HTML
 * @returns {string} 单行纯文本
 */
const textOf = (html) =>
  decodeEntities(
    String(html)
      .replace(/<br\s*\/?>/gi, ' ')
      .replace(/<[^>]+>/g, '')
  )
    .replace(/\s+/g, ' ')
    .trim()

/**
 * 相对链接解析：把 href 按 base 补全，失败时原样返回。
 *
 * @param {string} href 原始 href
 * @param {string} base 页面地址
 * @returns {string} 绝对地址或原值
 */
const absoluteUrl = (href, base) => {
  try {
    return new URL(href, base).toString()
  } catch {
    return href
  }
}

/**
 * HTML → Markdown 的最小实现：标题、段落、列表、引用、代码、表格、链接、强调、图片。
 * 先整体剥掉脚本/样式等非正文元素，再按块级标签切分；不追求像素级还原，只求模型可读。
 *
 * @param {string} html 原始 HTML
 * @param {string} [baseUrl] 用于补全相对链接与图片地址
 * @returns {{ title: string, markdown: string }} 页面标题与正文
 */
export const htmlToMarkdown = (html, baseUrl = '') => {
  const source = typeof html === 'string' ? html : ''
  const titleMatch = /<title[^>]*>([\s\S]*?)<\/title>/i.exec(source)
  const title = titleMatch ? textOf(titleMatch[1]) : ''

  let text = source
    .replace(/<!--[\s\S]*?-->/g, '')
    // 非正文元素整体删除（含内容）
    .replace(
      /<(script|style|noscript|template|iframe|object|embed|svg|canvas|video|audio)\b[\s\S]*?<\/\1>/gi,
      ''
    )
    .replace(
      /<(script|style|noscript|template|iframe|object|embed|svg|canvas|video|audio)\b[^>]*\/?>/gi,
      ''
    )
    // 代码块先占位，避免后续规则把里面的符号吃掉
    .replace(/<pre[^>]*>\s*<code[^>]*>([\s\S]*?)<\/code>\s*<\/pre>/gi, (match, code) => {
      const plain = decodeEntities(String(code).replace(/<[^>]+>/g, ''))
      return '\n\n\u0000CODE\u0000' + encodeURIComponent(plain) + '\u0000END\u0000\n\n'
    })

  // 表格：GFM
  text = text.replace(/<table\b[\s\S]*?<\/table>/gi, (table) => {
    const rows = []
    const rowMatches = table.match(/<tr\b[\s\S]*?<\/tr>/gi) || []
    for (const rowHtml of rowMatches) {
      const cells = []
      const cellMatches = rowHtml.match(/<(th|td)\b[\s\S]*?<\/\1>/gi) || []
      for (const cellHtml of cellMatches) {
        cells.push(textOf(cellHtml).replace(/\|/g, '\\|'))
      }
      if (cells.length > 0) {
        rows.push(cells)
      }
    }
    if (rows.length === 0) {
      return ''
    }
    let width = 0
    for (const row of rows) {
      width = Math.max(width, row.length)
    }
    const pad = (row) => {
      const copy = row.slice()
      while (copy.length < width) {
        copy.push('')
      }
      return copy
    }
    const line = (row) => '| ' + row.join(' | ') + ' |'
    const header = pad(rows[0])
    const lines = [line(header), '| ' + header.map(() => '---').join(' | ') + ' |']
    for (const row of rows.slice(1)) {
      lines.push(line(pad(row)))
    }
    return '\n\n' + lines.join('\n') + '\n\n'
  })

  text = text
    .replace(
      /<h([1-6])[^>]*>([\s\S]*?)<\/h\1>/gi,
      (match, level, inner) => '\n\n' + '#'.repeat(Number(level)) + ' ' + textOf(inner) + '\n\n'
    )
    .replace(/<blockquote[^>]*>([\s\S]*?)<\/blockquote>/gi, (match, inner) => {
      const lines = textOf(inner).split('\n')
      return '\n\n' + lines.map((line) => '> ' + line).join('\n') + '\n\n'
    })
    .replace(/<li[^>]*>([\s\S]*?)<\/li>/gi, (match, inner) => '\n- ' + textOf(inner))
    .replace(/<(ul|ol)[^>]*>/gi, '\n')
    .replace(/<\/(ul|ol)>/gi, '\n')
    .replace(/<hr[^>]*\/?>/gi, '\n\n---\n\n')
    .replace(/<br\s*\/?>/gi, '\n')
    .replace(
      /<(p|div|section|article|header|footer|main|aside|tr|figure|figcaption|form)\b[^>]*>/gi,
      '\n\n'
    )
    .replace(
      /<\/(p|div|section|article|header|footer|main|aside|tr|figure|figcaption|form)>/gi,
      '\n\n'
    )
    .replace(/<code[^>]*>([\s\S]*?)<\/code>/gi, (match, inner) => '`' + textOf(inner) + '`')
    .replace(
      /<(strong|b)[^>]*>([\s\S]*?)<\/\1>/gi,
      (match, tag, inner) => '**' + textOf(inner) + '**'
    )
    .replace(/<(em|i)[^>]*>([\s\S]*?)<\/\1>/gi, (match, tag, inner) => '*' + textOf(inner) + '*')
    .replace(
      /<img\b[^>]*alt=["']([^"']*)["'][^>]*src=["']([^"']+)["'][^>]*>/gi,
      (match, alt, src) => '![' + alt + '](' + absoluteUrl(src, baseUrl) + ')'
    )
    .replace(
      /<img\b[^>]*src=["']([^"']+)["'][^>]*>/gi,
      (match, src) => '![](' + absoluteUrl(src, baseUrl) + ')'
    )
    .replace(/<a\b[^>]*href=["']([^"']+)["'][^>]*>([\s\S]*?)<\/a>/gi, (match, href, inner) => {
      const label = textOf(inner)
      return label ? '[' + label + '](' + absoluteUrl(href, baseUrl) + ')' : ''
    })
    // 其余标签一律拆掉，只留文字
    .replace(/<[^>]+>/g, '')

  const placeholderCode = '\u0000CODE\u0000'
  const placeholderEnd = '\u0000END\u0000'
  text = decodeEntities(text)
  const parts = text.split(placeholderCode)
  let rebuilt = parts[0]
  for (let i = 1; i < parts.length; i += 1) {
    const chunk = parts[i]
    const endIndex = chunk.indexOf(placeholderEnd)
    const encoded = endIndex === -1 ? chunk : chunk.slice(0, endIndex)
    const rest = endIndex === -1 ? '' : chunk.slice(endIndex + placeholderEnd.length)
    let code = ''
    try {
      code = decodeURIComponent(encoded)
    } catch {
      code = encoded
    }
    rebuilt += '\n\n' + FENCE + '\n' + code + '\n' + FENCE + '\n\n' + rest
  }
  text = rebuilt
    .replace(/[ \t\u00a0]+/g, ' ')
    .replace(/ *\n */g, '\n')
    .replace(/\n{3,}/g, '\n\n')
    .trim()

  return { title, markdown: text }
}

/**
 * 按 Content-Type 判断能否抓取：HTML 走 Markdown 转换，其余文本类原样保留，二进制/PDF 拒绝。
 *
 * @param {string | null} contentType 响应头里的 Content-Type
 * @returns {'html' | 'text' | null} 可读类型；null 表示不支持
 */
export const classifyContentType = (contentType) => {
  const value = String(
    contentType === null || contentType === undefined ? '' : contentType
  ).toLowerCase()
  if (!value) {
    return null
  }
  if (value.includes('text/html') || value.includes('application/xhtml+xml')) {
    return 'html'
  }
  if (
    value.startsWith('text/') ||
    value.includes('application/json') ||
    value.includes('application/xml') ||
    value.includes('+xml') ||
    value.includes('application/javascript')
  ) {
    return 'text'
  }
  return null
}

/**
 * 从 Content-Type 里取字符集标签。
 *
 * @param {string | null} contentType 响应头
 * @returns {string} 形如 utf-8 / gbk；缺省 utf-8
 */
export const charsetOf = (contentType) => {
  const match = /charset=["']?([\w-]+)/i.exec(
    String(contentType === null || contentType === undefined ? '' : contentType)
  )
  return match ? match[1].toLowerCase() : 'utf-8'
}

/**
 * 解码响应字节：按声明的字符集解，标签不支持时退回 utf-8（不抛错，只可能替换字符）。
 *
 * @param {Uint8Array} bytes 响应体
 * @param {string} charset 字符集标签
 * @returns {string} 文本
 */
export const decodeBody = (bytes, charset) => {
  try {
    return new TextDecoder(charset, { fatal: false }).decode(bytes)
  } catch {
    return new TextDecoder('utf-8', { fatal: false }).decode(bytes)
  }
}

/**
 * 读响应体，超过上限即停止并取消剩余流。
 *
 * @param {Response} response 上游响应
 * @param {number} maxBytes 字节上限
 * @returns {Promise<{ bytes: Uint8Array, truncated: boolean }>} 读到的字节与是否截断
 */
const readCapped = async (response, maxBytes) => {
  if (!response.body) {
    return { bytes: new Uint8Array(0), truncated: false }
  }
  const reader = response.body.getReader()
  const chunks = []
  let total = 0
  let truncated = false
  for (;;) {
    const step = await reader.read()
    if (step.done) {
      break
    }
    const value = step.value
    if (!value) {
      continue
    }
    const remain = maxBytes - total
    if (value.byteLength > remain) {
      chunks.push(value.subarray(0, remain))
      total += remain
      truncated = true
      await reader.cancel().catch(() => {})
      break
    }
    chunks.push(value)
    total += value.byteLength
  }
  const merged = new Uint8Array(total)
  let offset = 0
  for (const chunk of chunks) {
    merged.set(chunk, offset)
    offset += chunk.byteLength
  }
  return { bytes: merged, truncated }
}

/**
 * 抓取一个 URL 并转成 Markdown（只 GET、只跟随同源重定向、全程复查 SSRF）。
 *
 * @param {string} rawUrl 目标 URL
 * @param {{ fetchImpl?: typeof fetch, resolve?: (host: string) => Promise<{ address: string }[]>, limits?: typeof FETCH_LIMITS }} [options]
 *   注入点：测试可替换 fetch 与 DNS 解析
 * @returns {Promise<{ url: string, title: string, markdown: string, truncated: boolean, bytes: number, contentType: string }>}
 * @throws {FetchToolError} URL 被拒、解析失败、超时、上游 4xx/5xx、内容类型不支持
 */
export const fetchPageAsMarkdown = async (rawUrl, options = {}) => {
  const limits = options.limits === undefined ? FETCH_LIMITS : options.limits
  const fetchImpl = options.fetchImpl === undefined ? fetch : options.fetchImpl
  const resolve = options.resolve === undefined ? defaultResolve : options.resolve
  let current = assertFetchableUrl(rawUrl)
  const origin = current.origin

  for (let hop = 0; ; hop += 1) {
    await assertPublicHost(current, resolve)
    let response
    try {
      response = await fetchImpl(current.toString(), {
        method: 'GET',
        redirect: 'manual',
        headers: {
          'user-agent': 'deepseek-chat-local/1.0 (+local fetch tool)',
          accept: 'text/html,application/xhtml+xml,text/*;q=0.9,application/json;q=0.8',
        },
        signal: AbortSignal.timeout(limits.timeoutMs),
      })
    } catch (error) {
      if (error instanceof FetchToolError) {
        throw error
      }
      const name = error && typeof error === 'object' ? error.name : ''
      if (name === 'TimeoutError' || name === 'AbortError') {
        throw new FetchToolError('timeout', '抓取超时（' + limits.timeoutMs + ' ms）', 504)
      }
      throw new FetchToolError(
        'network',
        '抓取失败：' + (error instanceof Error ? error.message : String(error)),
        502
      )
    }

    if (response.status >= 300 && response.status < 400) {
      const location = response.headers.get('location')
      if (response.body) {
        await response.body.cancel().catch(() => {})
      }
      if (!location) {
        throw new FetchToolError(
          'provider_error',
          '重定向响应（HTTP ' + response.status + '）没有 Location 头',
          502
        )
      }
      if (hop >= limits.maxRedirects) {
        throw new FetchToolError(
          'redirect_blocked',
          '重定向超过 ' + limits.maxRedirects + ' 次',
          502
        )
      }
      const next = assertFetchableUrl(new URL(location, current).toString())
      if (next.origin !== origin) {
        throw new FetchToolError(
          'redirect_blocked',
          '不自动跟随跨域重定向（' + next.origin + '），请直接抓取该地址',
          502
        )
      }
      current = next
      continue
    }

    if (!response.ok) {
      if (response.body) {
        await response.body.cancel().catch(() => {})
      }
      throw new FetchToolError('upstream_status', '目标站点返回 HTTP ' + response.status, 502)
    }

    const contentType = response.headers.get('content-type')
    const kind = classifyContentType(contentType)
    if (!kind) {
      if (response.body) {
        await response.body.cancel().catch(() => {})
      }
      throw new FetchToolError(
        'unsupported_content_type',
        '不支持的内容类型：' + String(contentType === null ? 'unknown' : contentType),
        415
      )
    }

    const capped = await readCapped(response, limits.maxBytes)
    const bodyText = decodeBody(capped.bytes, charsetOf(contentType))
    const converted =
      kind === 'html'
        ? htmlToMarkdown(bodyText, current.toString())
        : { title: '', markdown: FENCE + '\n' + bodyText.trim() + '\n' + FENCE }
    const overflow = converted.markdown.length > limits.maxChars
    const markdown = overflow
      ? converted.markdown.slice(0, limits.maxChars) +
        '\n\n…（正文超过 ' +
        limits.maxChars +
        ' 字符，已截断）'
      : converted.markdown
    return {
      url: current.toString(),
      title: converted.title,
      markdown,
      truncated: capped.truncated || overflow,
      bytes: capped.bytes.byteLength,
      contentType: String(contentType === null ? '' : contentType),
    }
  }
}
