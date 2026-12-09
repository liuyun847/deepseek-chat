import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { useIsMobile } from '../../app/viewport.js'
import {
  buildMessageVersions,
  getVisibleMessages,
  type MessageVersions,
} from '../../services/chat/branches.js'
import { selectMessageVersion } from '../../services/chat/store.js'
import type { Session } from '../../services/chat/types.js'
import { closeSearchPanel } from '../search/searchPanelState.js'
import { AssistantMessage } from './AssistantMessage.js'
import { JumpToLatestContext, ScrollToBottomContext } from './scrollContext.js'
import { UserMessage } from './UserMessage.js'
import type { Message } from '../../services/chat/types.js'

/**
 * 会话共用可重试的附件上传失败入口，覆盖当前提问与历史消息中的附件。
 * 点击后按失败的回答重新补传附件并请求。
 */
const getUploadRetryId = (messages: Message[], streaming: boolean) => {
  const last = messages.at(-1)
  return !streaming &&
    last?.role === 'assistant' &&
    last.status === 'error' &&
    last.error?.kind === 'upload' &&
    last.error.retryable
    ? last.id
    : null
}
import styles from './MessageList.module.css'

/** 距底部小于该值时视为在底部，流式内容增长时跟随 */
const STICKY_THRESHOLD = 40
/** 正文首行的锚点：只有正在流式输出的那条回复的正文容器带这个标记 */
const ANCHOR_SELECTOR = '[data-scroll-anchor]'
/** 正文容器的稳定标记：流结束后仍然保留，用来把输出结束时的阅读位置钉在原处 */
const BODY_SELECTOR = '[data-answer-body]'
const EMPTY_VERSIONS: MessageVersions = { ids: [], index: -1 }

/**
 * 元素到滚动层视口上边缘的距离（px）：> 0 表示还在上边缘之下，< 0 表示已经越过。
 * 每次都用实时布局量取 —— 上方思维链增长、窗口缩放、字体折行都会自动反映，不用固定像素阈值。
 *
 * @param el 当前滚动层（桌面端是消息列表外层，移动端是内层）
 * @param anchor 要测量的元素，通常是正文容器（正文第一行就在它的上边缘）
 * @returns 距离；没有元素时返回 null
 */
const topGap = (el: HTMLElement, anchor: Element | null) =>
  anchor ? anchor.getBoundingClientRect().top - el.getBoundingClientRect().top : null

export const MessageList = ({
  session,
  streaming,
  footer,
}: {
  session: Session
  streaming: boolean
  footer: React.ReactNode
}) => {
  const isMobile = useIsMobile()
  const scrollRef = useRef<HTMLDivElement>(null)
  const contentRef = useRef<HTMLDivElement>(null)
  const stickyRef = useRef(true)
  /** 正文首行已经贴到视口上边缘：保持当前滚动位置，不再把内容往上顶 */
  const boundaryRef = useRef(false)
  /**
   * 冻结时正文所在的那个元素。流结束后 data-scroll-anchor 标记会被摘掉，
   * 靠它继续量取正文首行的位置，把阅读位置钉住。
   */
  const anchorElRef = useRef<Element | null>(null)
  const scrollTopRef = useRef(0)
  /** 「跳到最新」按钮是否显示：离底部超过 STICKY_THRESHOLD 时为真 */
  const [canJump, setCanJump] = useState(false)
  const canJumpRef = useRef(false)
  /**
   * 用户刚点过「跳到最新」：明确表示要看最新内容，因此暂停「正文首行贴上边缘就冻结」的自动行为，
   * 直到他自己再上翻、或开始新的一轮输出（那时恢复自动冻结）。
   */
  const followExplicitRef = useRef(false)
  /**
   * 输出已结束：此后不再有任何「滚到底」的动作，只抵消布局变化（见 scrollToBottom）。
   * 用户自己滚动、点「跳到最新」、切换会话版本或开始新的一轮时才解除。
   */
  const settledRef = useRef(false)
  /** 输出结束的那一帧：连布局修正都不做，保证「结束」这个时刻零滚动 */
  const settleFrameRef = useRef(false)
  /**
   * 结束时用户正在看的位置：这个元素在视口里的偏移保持不变。
   * 优先用流式期间冻结的正文首行；没有冻结时用最后一条正文容器。
   */
  const settledAnchorRef = useRef<{ el: Element; offset: number } | null>(null)
  /**
   * 结束时用户是否就在底部：是的话「跳到最新」保持隐藏 ——
   * 收尾渲染会把操作区、来源统计长在下方（还可能有思维链收起），距离因此变大，
   * 但那不是用户离开了底部。
   */
  const settledAtBottomRef = useRef(false)
  /**
   * 输出过程中「用户是否就在底部」的实时判断（由 syncCanJump 按实时距离维护）。
   * 结束那一刻据此决定按钮的初始显隐：收尾渲染会让距离立刻变大，不能拿那一刻的距离判断。
   */
  const atBottomRef = useRef(true)
  /**
   * 最近一次「用户真的在滚」的输入时刻（滚轮 / 触摸 / 按键 / 按下）。
   * 浏览器自己钳位（内容变短）、收尾重排都会产生 scroll 事件且位置看起来像用户滚的，
   * 只凭位置差判断会把「输出结束」误判成用户上滑，所以解除 settled 要额外要求有输入。
   */
  const userInputAtRef = useRef(0)
  const restoreScrollRef = useRef<{ messageId: string; top: number } | null>(null)
  const messages = getVisibleMessages(session)
  const [previousVersions, setPreviousVersions] = useState(() =>
    buildMessageVersions(session, new Map())
  )
  const versions = useMemo(
    () => buildMessageVersions(session, previousVersions),
    [session, previousVersions]
  )
  if (versions !== previousVersions) {
    setPreviousVersions(versions)
  }
  const lastMessageId = messages.at(-1)?.id
  // 渲染期检测「输出结束」这一帧：子组件的 layoutEffect（Markdown 的 onUpdate）会先于本组件的
  // effect 调用 scrollToBottom，所以结束标记必须在渲染里立起来，不能等 effect。
  const wasStreamingRef = useRef(streaming)
  if (wasStreamingRef.current !== streaming) {
    wasStreamingRef.current = streaming
    settleFrameRef.current = !streaming
  }
  /**
   * 解除「正文首行已到上边缘」的冻结：允许重新跟随、重新判定边界。
   * 切换会话、出现新消息、重新开始输出、用户自己滚动时调用。
   */
  const releaseBoundary = useCallback(() => {
    boundaryRef.current = false
    anchorElRef.current = null
  }, [])

  /**
   * 选出「阅读位置」的参照元素：它应当始终停在视口里的同一处。
   * 优先用流式期间已被冻结的正文首行（屏幕上就在上边缘）；否则用最后一条正文容器 ——
   * 输出结束时上方的思维链会收起，这层高度变化只会推走它前面的内容，钉住它就能让用户看到的字不动。
   *
   * @param el 当前滚动层
   * @returns 参照元素；没有正文（例如只有思考、被停止的回复）时返回 null
   */
  const pickAnchor = (el: HTMLElement): Element | null => {
    const frozen = anchorElRef.current
    const bodies = frozen?.isConnected ? [frozen] : Array.from(el.querySelectorAll(BODY_SELECTOR))
    return bodies.at(-1) ?? null
  }

  /**
   * 进入「输出已结束」状态：这一刻不滚动，只记下阅读位置与结束瞬间是否就在底部。
   * 之后每次布局变化（思维链收起、窗口缩放、操作区出现）都靠这个参照把位置补回去。
   *
   * @sideeffect 置 settledRef / settledAnchorRef / settledAtBottomRef / scrollTopRef
   */
  const enterSettled = useCallback(() => {
    const el = scrollRef.current
    settledRef.current = true
    settleFrameRef.current = false
    followExplicitRef.current = false
    if (!el) {
      settledAnchorRef.current = null
      return
    }
    const anchor = pickAnchor(el)
    const gap = anchor ? topGap(el, anchor) : null
    settledAnchorRef.current = anchor && gap !== null ? { el: anchor, offset: gap } : null
    // 用输出过程中的实时判断，而不是这一刻的距离：收尾渲染（操作区、来源统计）本身
    // 就会让距离变大，那不代表用户离开了底部
    settledAtBottomRef.current = atBottomRef.current
    scrollTopRef.current = el.scrollTop
  }, [])

  /** 退出「输出已结束」状态：交还给正常的跟随逻辑（用户动作、新消息、新的一轮输出） */
  const releaseSettled = useCallback(() => {
    settledRef.current = false
    settleFrameRef.current = false
    settledAnchorRef.current = null
  }, [])

  /**
   * 跟随底部：内容增长时把内容滚到底，但不会把「正在输出的正文第一行」顶出视口上边缘。
   *
   * 贴底会把它顶出视口时，只滚到它刚好贴住上边缘并记下已到边界（boundaryRef）；
   * 之后内容继续增长也不再上滚，只在它被上方布局变化推走时（思维链自动折叠、窗口缩放等）
   * 把滚动位置补回去，保持用户正在读的位置不动 —— 直到用户自己滚回底部附近。
   *
   * 输出结束之后（settledRef）不再有任何「滚到底」的动作：只把结束时的阅读位置钉住。
   */
  const scrollToBottom = useCallback(() => {
    const el = scrollRef.current
    if (!el) {
      return
    }
    if (settleFrameRef.current) {
      // 输出结束的那一帧：收尾渲染会把视口拉到消息结尾，这里一律不做滚动动作
      scrollTopRef.current = el.scrollTop
      return
    }
    if (settledRef.current) {
      // 输出已结束：只抵消布局变化，保持结束时的阅读位置；绝不主动滚到底
      const keep = settledAnchorRef.current
      if (!keep) {
        return
      }
      if (!keep.el.isConnected) {
        // 参照元素被换掉（切换版本、消息重建）：失去意义，就此停手
        settledAnchorRef.current = null
        return
      }
      const drift = topGap(el, keep.el)
      if (drift === null) {
        return
      }
      const limit = el.scrollHeight - el.clientHeight
      if (keep.offset > 0) {
        // 结束那一刻用户在正文上方读思考过程：那段内容马上会被收起，位置没得补，
        // 与其把视口拖去别处，不如就让滚动位置原地不动。
        // 唯一的例外是浏览器已经把位置钳到内容末尾（阅读位置本身已不存在，屏幕上是消息结尾），
        // 这时改成把正文首行对准视口上边缘 —— 人停在正文开头，而不是被甩到结尾。
        if (settledAtBottomRef.current || el.scrollTop < limit - 1 || Math.abs(drift) <= 0.5) {
          return
        }
        el.scrollTop += drift
        settledAnchorRef.current = { el: keep.el, offset: 0 }
        scrollTopRef.current = el.scrollTop
        return
      }
      const delta = drift - keep.offset
      if (Math.abs(delta) <= 0.5) {
        return
      }
      const next = Math.min(Math.max(el.scrollTop + delta, 0), Math.max(limit, 0))
      if (next === el.scrollTop) {
        // 位置被内容边界卡住：想钉住的画面到不了，接受现状，别反复写同一个值
        settledAnchorRef.current = { el: keep.el, offset: drift }
        return
      }
      el.scrollTop = next
      scrollTopRef.current = el.scrollTop
      return
    }
    if (boundaryRef.current) {
      // 已到边界：不跟随新内容，只抵消布局变化带来的位移（正文首行始终贴住上边缘）
      const anchor = anchorElRef.current
      if (!anchor) {
        return
      }
      if (!anchor.isConnected) {
        // 切换回答版本等操作会把锚点元素换掉，此时旧的阅读位置已经没有意义
        releaseBoundary()
        return
      }
      const gap = topGap(el, anchor)
      if (gap !== null && Math.abs(gap) > 0.5) {
        el.scrollTop += gap
        scrollTopRef.current = el.scrollTop
      }
      return
    }
    if (!stickyRef.current) {
      return
    }
    const bottom = el.scrollHeight - el.clientHeight
    const anchor = el.querySelector(ANCHOR_SELECTOR)
    const gap = topGap(el, anchor)
    // 贴底会把这个正文第一行顶出视口：只滚到它刚好贴住上边缘，然后停在这里。
    // 用户点过「跳到最新」时不冻结 —— 他要的就是跟着最新内容走。
    if (!followExplicitRef.current && gap !== null && gap >= 0 && bottom > el.scrollTop + gap) {
      el.scrollTop += gap
      boundaryRef.current = true
      anchorElRef.current = anchor
    } else {
      el.scrollTop = bottom
    }
    scrollTopRef.current = el.scrollTop
  }, [releaseBoundary])

  /**
   * 同步「跳到最新」按钮的显隐：只看离底部的距离，因此
   * - 跟随底部时（含正在输出）距离≈0 → 隐藏；
   * - 用户上翻、或输出被钉在「正文首行贴上边缘」时距离很大 → 显示，点一下就回到最新。
   * 输出结束的那一刻会把操作区、来源统计长在下方，这部分不算「用户离开底部」，
   * 否则每答完一条就凭空冒出按钮（结束时本来就在底部时按钮保持隐藏）。
   * 用 ref 挡住同值写入，避免滚动时每次事件都触发一次重渲染。
   */
  const syncCanJump = useCallback(() => {
    const el = scrollRef.current
    if (!el) {
      return
    }
    const distance = el.scrollHeight - el.scrollTop - el.clientHeight
    if (!settledRef.current) {
      // 实时记录：输出结束那一刻用它判断「结束时用户是不是就在底部」
      atBottomRef.current = distance <= STICKY_THRESHOLD
    }
    const visible =
      !(settledRef.current && settledAtBottomRef.current) && distance > STICKY_THRESHOLD
    if (visible === canJumpRef.current) {
      return
    }
    canJumpRef.current = visible
    setCanJump(visible)
  }, [])

  /**
   * 跳到最新：解除「正文首行贴上边缘」的冻结并恢复跟随，然后直接滚到真正底部。
   * 与 scrollToBottom 的区别是它会无条件贴底 —— 用户点按钮就是要看最新那条。
   */
  const jumpToLatest = useCallback(() => {
    const el = scrollRef.current
    if (!el) {
      return
    }
    stickyRef.current = true
    followExplicitRef.current = true
    releaseBoundary()
    releaseSettled()
    el.scrollTop = el.scrollHeight - el.clientHeight
    scrollTopRef.current = el.scrollTop
    syncCanJump()
  }, [releaseBoundary, releaseSettled, syncCanJump])

  // 内容、键盘和输入框高度变化时，继续遵循当前跟随状态。
  useLayoutEffect(() => {
    const content = contentRef.current
    const scroll = scrollRef.current
    if (!content || !scroll) {
      return
    }
    const observer = new ResizeObserver(() => {
      scrollToBottom()
      syncCanJump()
    })
    observer.observe(content)
    observer.observe(scroll)
    return () => observer.disconnect()
  }, [isMobile, scrollToBottom, syncCanJump])

  // 切换版本后将选择器留在原位置，避免回答长短变化导致操作区跳出视口。
  useLayoutEffect(() => {
    const anchor = restoreScrollRef.current
    const scroll = scrollRef.current
    if (anchor && scroll) {
      const switcher = scroll.querySelector<HTMLElement>(
        `[data-message-version="${CSS.escape(anchor.messageId)}"]`
      )
      if (switcher) {
        scroll.scrollTop += switcher.getBoundingClientRect().top - anchor.top
      }
      restoreScrollRef.current = null
      return
    }
    stickyRef.current = true
    releaseBoundary()
    releaseSettled()
    scrollToBottom()
    syncCanJump()
  }, [session.id, lastMessageId, scrollToBottom, releaseBoundary, releaseSettled, syncCanJump])

  // 输出状态切换的两个边界：
  // - 开始输出：重新判定边界并恢复自动跟随（上一条正文的「已到边界」不该挡住这一次；
  //   手动「跳到最新」的例外也在这里复位）；
  // - 输出结束：进入「不再自动滚动」状态，此刻不产生任何滚动动作，只记下阅读位置。
  useLayoutEffect(() => {
    if (streaming) {
      followExplicitRef.current = false
      releaseSettled()
      releaseBoundary()
      return
    }
    // 挂载时 streaming 本来就是 false（历史会话或刚切过来），那不是「输出结束」
    if (settleFrameRef.current) {
      enterSettled()
    }
  }, [streaming, releaseBoundary, releaseSettled, enterSettled])

  useEffect(closeSearchPanel, [session.id, lastMessageId])

  const selectVersion = useCallback(
    (messageId: string, anchorTop: number) => {
      if (streaming) {
        return
      }
      restoreScrollRef.current = { messageId, top: anchorTop }
      stickyRef.current = false
      releaseBoundary()
      releaseSettled()
      closeSearchPanel()
      selectMessageVersion(session.id, messageId)
    },
    [session.id, streaming, releaseBoundary, releaseSettled]
  )

  // 跨移动端断点时切换滚动层，并保持输入框及当前阅读位置。
  useLayoutEffect(() => {
    const el = scrollRef.current
    if (!el) {
      return
    }
    if (stickyRef.current && !boundaryRef.current) {
      scrollToBottom()
    } else {
      el.scrollTop = scrollTopRef.current
    }
    syncCanJump()
    const onScroll = () => {
      const nearBottom = el.scrollHeight - el.scrollTop - el.clientHeight < STICKY_THRESHOLD
      // 自己滚的位置（跟随、边界修正）已经同步进 scrollTopRef，位置没变说明不是用户滚的
      const byUser = el.scrollTop !== scrollTopRef.current
      // 仅当这次滚动紧跟着真实输入时才当成用户动作：内容变短被浏览器钳位不算
      if (byUser && performance.now() - userInputAtRef.current < 500) {
        // 用户自己动了：结束后的「钉住阅读位置」到此交还给他
        releaseSettled()
      }
      // 仅在用户向上滚动时停止跟随底部，布局或内容增高时保持跟随状态。
      if (nearBottom) {
        stickyRef.current = true
        if (byUser) {
          // 用户滚回底部附近：恢复跟随，并解除「正文首行已到上边缘」的冻结
          releaseBoundary()
        }
      } else if (byUser && el.scrollTop < scrollTopRef.current) {
        // 用户自己上滚：停止跟随，同时不再钉住正文首行（让用户自由翻看），
        // 手动跳转后的「例外跟随」到此结束，恢复自动冻结
        stickyRef.current = false
        followExplicitRef.current = false
        releaseBoundary()
      }
      scrollTopRef.current = el.scrollTop
      syncCanJump()
    }
    const markUserInput = () => {
      userInputAtRef.current = performance.now()
    }
    el.addEventListener('scroll', onScroll, { passive: true })
    for (const type of ['wheel', 'touchmove', 'pointerdown', 'keydown']) {
      el.addEventListener(type, markUserInput, { passive: true })
    }
    return () => {
      el.removeEventListener('scroll', onScroll)
      for (const type of ['wheel', 'touchmove', 'pointerdown', 'keydown']) {
        el.removeEventListener(type, markUserInput)
      }
    }
  }, [isMobile, scrollToBottom, releaseBoundary, releaseSettled, syncCanJump])

  const lastIndex = messages.length - 1
  const uploadRetryId = getUploadRetryId(messages, streaming)
  // 每次渲染重建对象会让订阅方白重渲染，按依赖记忆化
  const jumpState = useMemo(() => ({ canJump, jumpToLatest }), [canJump, jumpToLatest])
  return (
    <ScrollToBottomContext.Provider value={scrollToBottom}>
      <JumpToLatestContext.Provider value={jumpState}>
        <div ref={isMobile ? undefined : scrollRef} className={styles.container}>
          <div ref={isMobile ? scrollRef : undefined} className={styles.scroll}>
            <div ref={contentRef} className={styles.column}>
              {messages.map((message, index) =>
                message.role === 'user' ? (
                  <UserMessage
                    key={message.id}
                    sessionId={session.id}
                    message={message}
                    retryUploadId={uploadRetryId}
                    isFirst={index === 0}
                    isLast={index === lastIndex || index === lastIndex - 1}
                    busy={streaming}
                    versions={versions.get(message.id) ?? EMPTY_VERSIONS}
                    onSelectVersion={selectVersion}
                  />
                ) : (
                  <AssistantMessage
                    key={message.id}
                    sessionId={session.id}
                    message={message}
                    isLast={index === lastIndex}
                    streaming={streaming && index === lastIndex}
                    busy={streaming}
                    versions={versions.get(message.id) ?? EMPTY_VERSIONS}
                    onSelectVersion={selectVersion}
                  />
                )
              )}
            </div>
          </div>
          {footer}
        </div>
      </JumpToLatestContext.Provider>
    </ScrollToBottomContext.Provider>
  )
}
