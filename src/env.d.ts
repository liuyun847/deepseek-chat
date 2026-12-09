declare module '*.module.css' {
  const classes: Record<string, string>
  export default classes
}

declare module '*.css' {}

/** 公开 API 的地址，见 rspack.config.ts 的 createConfig */
declare const __API_ORIGIN__: string

/** 构建期内置的 API Key（来自 .secrets/api-key.txt，见 rspack.config.ts）；没有密钥文件时为空串 */
declare const __DS_BUILTIN_API_KEY__: string

/**
 * 构建期内置的第三方搜索 Key（Tavily 协议，来自 .secrets/tavily-key.txt 或 TAVILY_API_KEY，见 rspack.config.ts）。
 * 没有密钥文件/环境变量时为空串，此时只能在设置里手填。
 */
declare const __DS_BUILTIN_SEARCH_KEY__: string

/** Prism 语言包通过副作用注册到全局 Prism */
declare module 'prismjs/components/*' {}

/** KaTeX 化学公式扩展通过副作用注册到 KaTeX */
declare module 'katex/contrib/mhchem' {}
