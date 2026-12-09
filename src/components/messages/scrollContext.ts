import { createContext, useContext } from 'react'

/**
 * 渲染更新后请求跟随底部；由消息列表按当前跟随状态与「正文首行是否已贴到视口上边缘」决定实际滚到哪。
 * 用户上滑离开底部、或正文首行已到上边缘时由列表忽略。
 */
export const ScrollToBottomContext = createContext<() => void>(() => {})

export const useScrollToBottom = () => useContext(ScrollToBottomContext)

/** 「跳到最新」按钮的状态与动作：是否显示、点击后做什么 */
export type JumpToLatestState = {
  /** 当前滚动位置离底部足够远（用户上翻，或输出被钉在正文首行）时为 true */
  canJump: boolean
  /** 滚到最新一条消息的底部，并恢复跟随 */
  jumpToLatest: () => void
}

const IDLE_JUMP: JumpToLatestState = { canJump: false, jumpToLatest: () => {} }

/**
 * 由消息列表提供：输入框上方那个悬浮按钮据此显隐与跳转。
 * 不在会话页（欢迎页）时拿到的是空实现，按钮不渲染。
 */
export const JumpToLatestContext = createContext<JumpToLatestState>(IDLE_JUMP)

export const useJumpToLatest = () => useContext(JumpToLatestContext)
