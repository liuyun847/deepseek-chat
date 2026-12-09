// /tools/fetch 的单元测试（node --test）：SSRF 拒绝、重定向策略、体积/字符集/类型上限、HTML→Markdown
import assert from 'node:assert/strict'
import { describe, it } from 'node:test'
import {
  FETCH_LIMITS,
  FetchToolError,
  assertFetchableUrl,
  assertPublicHost,
  classifyContentType,
  decodeBody,
  decodeEntities,
  fetchPageAsMarkdown,
  htmlToMarkdown,
  isBlockedIp,
} from './fetch-tool.mjs'

/** 断言某个 promise 以 FetchToolError 的指定 code 失败 */
const rejectsWith = async (promise, code) => {
  await assert.rejects(promise, (error) => {
    assert.ok(error instanceof FetchToolError, '应为 FetchToolError，实际：' + error)
    assert.equal(error.code, code, '错误码不符：' + error.code + ' / ' + error.message)
    return true
  })
}

/** 构造一个最小 Response（带 body 流） */
const responseOf = (status, headers, body = '') => {
  const bytes = new TextEncoder().encode(body)
  return new Response(bytes, { status, headers })
}

describe('SSRF：地址判定', () => {
  it('回环/私有/链路本地/元数据/CGNAT/组播一律拒绝', () => {
    for (const ip of [
      '127.0.0.1',
      '127.1.2.3',
      '10.0.0.8',
      '172.16.0.1',
      '172.31.255.254',
      '192.168.1.1',
      '169.254.169.254', // 云元数据
      '169.254.1.1',
      '100.64.0.1',
      '0.0.0.0',
      '224.0.0.1',
      '255.255.255.255',
      '::1',
      '::',
      'fe80::1',
      'fd00::1',
      '::ffff:127.0.0.1',
    ]) {
      assert.equal(isBlockedIp(ip), true, ip + ' 应被拒绝')
    }
  })

  it('公网地址放行', () => {
    for (const ip of ['8.8.8.8', '1.1.1.1', '202.96.128.86', '2606:4700:4700::1111']) {
      assert.equal(isBlockedIp(ip), false, ip + ' 应放行')
    }
  })

  it('URL 层：只允许 http/https，拒绝凭据、超长与本机主机名', () => {
    assert.equal(assertFetchableUrl('https://example.com/a?b=1').origin, 'https://example.com')
    for (const bad of [
      'ftp://example.com/x',
      'file:///etc/passwd',
      'https://user:pass@example.com/',
      'http://localhost:7789/api/health',
      'http://foo.localhost/',
      'http://metadata.google.internal/computeMetadata/v1/',
      'http://127.0.0.1:7789/api/health',
      'http://169.254.169.254/latest/meta-data/',
      'http://[::1]:7789/',
      'http://192.168.1.1/',
      'http://example.com/' + 'a'.repeat(FETCH_LIMITS.maxUrlLength),
      '不是 URL',
      '',
    ]) {
      assert.throws(() => assertFetchableUrl(bad), FetchToolError, '应拒绝：' + bad)
    }
  })

  it('域名解析到内网地址时拒绝（防 DNS 指向内网）', async () => {
    const resolve = async () => [{ address: '169.254.169.254' }]
    await rejectsWith(assertPublicHost(new URL('https://evil.example/'), resolve), 'blocked_url')
    const mixed = async () => [{ address: '93.184.216.34' }, { address: '10.0.0.5' }]
    await rejectsWith(assertPublicHost(new URL('https://evil.example/'), mixed), 'blocked_url')
    const good = async () => [{ address: '93.184.216.34' }]
    await assert.doesNotReject(assertPublicHost(new URL('https://example.com/'), good))
  })

  it('127.0.0.1 与 169.254.169.254：发请求之前就被拦下', async () => {
    let called = 0
    const fetchImpl = async () => {
      called += 1
      return responseOf(200, { 'content-type': 'text/html' }, '<p>x</p>')
    }
    await rejectsWith(
      fetchPageAsMarkdown('http://127.0.0.1:7789/api/health', { fetchImpl }),
      'blocked_url'
    )
    await rejectsWith(
      fetchPageAsMarkdown('http://169.254.169.254/latest/meta-data/', { fetchImpl }),
      'blocked_url'
    )
    assert.equal(called, 0, '被拒绝的地址不应发出任何请求')
  })
})

describe('抓取：重定向与上限', () => {
  it('跟随同源重定向', async () => {
    const seen = []
    const fetchImpl = async (url) => {
      seen.push(url)
      if (url.endsWith('/start')) {
        return responseOf(302, { location: '/final' })
      }
      return responseOf(
        200,
        { 'content-type': 'text/html; charset=utf-8' },
        '<html><head><title>标题</title></head><body><h1>正文</h1></body></html>'
      )
    }
    const page = await fetchPageAsMarkdown('https://example.com/start', {
      fetchImpl,
      resolve: async () => [{ address: '93.184.216.34' }],
    })
    assert.deepEqual(seen, ['https://example.com/start', 'https://example.com/final'])
    assert.equal(page.title, '标题')
    assert.match(page.markdown, /# 正文/)
  })

  it('跨域重定向拒绝', async () => {
    const fetchImpl = async () => responseOf(302, { location: 'https://other.example/x' })
    await rejectsWith(
      fetchPageAsMarkdown('https://example.com/a', {
        fetchImpl,
        resolve: async () => [{ address: '93.184.216.34' }],
      }),
      'redirect_blocked'
    )
  })

  it('重定向次数上限', async () => {
    const fetchImpl = async () => responseOf(302, { location: '/loop' })
    await rejectsWith(
      fetchPageAsMarkdown('https://example.com/loop', {
        fetchImpl,
        resolve: async () => [{ address: '93.184.216.34' }],
      }),
      'redirect_blocked'
    )
  })

  it('重定向到内网地址同样拒绝（每一跳都复查）', async () => {
    const fetchImpl = async () =>
      responseOf(302, { location: 'http://169.254.169.254/latest/meta-data/' })
    await rejectsWith(
      fetchPageAsMarkdown('https://example.com/a', {
        fetchImpl,
        resolve: async () => [{ address: '93.184.216.34' }],
      }),
      'blocked_url'
    )
  })

  it('响应体超上限时截断而不是失败', async () => {
    const big = 'x'.repeat(FETCH_LIMITS.maxBytes + 1024)
    const fetchImpl = async () => responseOf(200, { 'content-type': 'text/plain' }, big)
    const page = await fetchPageAsMarkdown('https://example.com/big', {
      fetchImpl,
      resolve: async () => [{ address: '93.184.216.34' }],
    })
    assert.equal(page.truncated, true)
    assert.ok(page.bytes <= FETCH_LIMITS.maxBytes + 1, '读入字节应有上限：' + page.bytes)
  })

  it('二进制类型拒绝；HTML 与纯文本接受', async () => {
    await rejectsWith(
      fetchPageAsMarkdown('https://example.com/a.pdf', {
        fetchImpl: async () => responseOf(200, { 'content-type': 'application/pdf' }, '%PDF'),
        resolve: async () => [{ address: '93.184.216.34' }],
      }),
      'unsupported_content_type'
    )
    assert.equal(classifyContentType('text/html; charset=utf-8'), 'html')
    assert.equal(classifyContentType('application/xhtml+xml'), 'html')
    assert.equal(classifyContentType('text/plain'), 'text')
    assert.equal(classifyContentType('application/pdf'), null)
    assert.equal(classifyContentType(null), null)
  })

  it('上游错误状态转为 502', async () => {
    await rejectsWith(
      fetchPageAsMarkdown('https://example.com/missing', {
        fetchImpl: async () => responseOf(404, { 'content-type': 'text/html' }, 'nope'),
        resolve: async () => [{ address: '93.184.216.34' }],
      }),
      'upstream_status'
    )
  })

  it('超时转为 timeout', async () => {
    const fetchImpl = async () => {
      const error = new Error('timed out')
      error.name = 'TimeoutError'
      throw error
    }
    await rejectsWith(
      fetchPageAsMarkdown('https://example.com/slow', {
        fetchImpl,
        resolve: async () => [{ address: '93.184.216.34' }],
        limits: { ...FETCH_LIMITS, timeoutMs: 10 },
      }),
      'timeout'
    )
  })
})

describe('HTML → Markdown', () => {
  it('标题/段落/列表/链接/强调/代码', () => {
    const html = [
      '<html><head><title>示例页</title><style>.a{color:red}</style></head><body>',
      '<h1>一级标题</h1><p>正文段落，<strong>加粗</strong> 与 <em>斜体</em>。</p>',
      '<ul><li>甲</li><li>乙</li></ul>',
      '<pre><code>const a = 1 &lt; 2</code></pre>',
      '<p><a href="/rel">相对链接</a></p>',
      '<script>alert(1)</script>',
      '</body></html>',
    ].join('')
    const { title, markdown } = htmlToMarkdown(html, 'https://example.com/dir/page')
    assert.equal(title, '示例页')
    assert.match(markdown, /^# 一级标题$/m)
    assert.match(markdown, /\*\*加粗\*\*/)
    assert.match(markdown, /\*斜体\*/)
    assert.match(markdown, /- 甲/)
    assert.match(markdown, /- 乙/)
    assert.match(markdown, /const a = 1 < 2/)
    assert.match(markdown, /\[相对链接\]\(https:\/\/example\.com\/rel\)/)
    assert.doesNotMatch(markdown, /alert\(1\)/)
    assert.doesNotMatch(markdown, /color:red/)
  })

  it('表格转 GFM，单元格里的竖线被转义', () => {
    const html =
      '<table><thead><tr><th>项目</th><th>值</th></tr></thead><tbody><tr><td>a|b</td><td>1</td></tr></tbody></table>'
    const { markdown } = htmlToMarkdown(html)
    assert.match(markdown, /\| 项目 \| 值 \|/)
    assert.match(markdown, /\| --- \| --- \|/)
    assert.match(markdown, /a\\\|b/)
  })

  it('实体解码与空白折叠', () => {
    // &nbsp; 解成一个普通空格，decodeEntities 本身不折叠空白
    assert.equal(decodeEntities('a &amp; b &lt;c&gt; &#65; &#x42; &nbsp;d'), 'a & b <c> A B  d')
    // 源码里的连续换行被压成单个空行，空 div 不留痕迹（Markdown 里段内换行等价于空格）
    assert.equal(htmlToMarkdown('<p>多行\n\n\n文本</p><div> </div>').markdown, '多行\n\n文本')
  })

  it('按声明的字符集解码，未知标签退回 utf-8', () => {
    const gbk = Buffer.from([0xd6, 0xd0, 0xce, 0xc4]) // 「中文」的 GBK 编码
    assert.equal(decodeBody(new Uint8Array(gbk), 'gbk'), '中文')
    const utf8 = new TextEncoder().encode('中文')
    assert.equal(decodeBody(utf8, '不存在的编码'), '中文')
  })
})
