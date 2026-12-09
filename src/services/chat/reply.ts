import type {
  AssistantBlockParam,
  FileBlockParam,
  MessageParam,
  MessageStreamEvent,
  OutputBlockStart,
  ServerToolUseBlock,
  TextBlockParam,
} from '../api/types.js'
import type {
  AssistantMessage,
  FileAttachment,
  Message,
  ReplyBlock,
  ReplyStatus,
  UserMessage,
} from './types.js'

/**
 * 文件按 Files API 的 file_id（附件的 serverId）引用：图片用 image 块，其余用 document 块。
 * 发送前 streamReply 会先补齐 serverId；仍为 null 的是本地没有原件的附件，不进入请求。
 */
const toFileBlocks = (files: FileAttachment[]): FileBlockParam[] =>
  files.flatMap(({ serverId, isImage }) =>
    serverId
      ? [
          {
            type: isImage ? 'image' : 'document',
            source: { type: 'file', file_id: serverId },
          },
        ]
      : []
  )

const toReplyBlock = (block: OutputBlockStart, now: number): ReplyBlock | null => {
  switch (block.type) {
    case 'text':
      return { type: 'text', text: block.text, citations: block.citations ?? [] }
    case 'thinking':
      return {
        type: 'thinking',
        thinking: block.thinking,
        signature: block.signature,
        startedAt: now,
      }
    case 'server_tool_use':
    case 'web_search_tool_result':
    case 'web_fetch_tool_result':
      return block
    default:
      return null
  }
}

const updateBlock = (
  reply: AssistantMessage,
  index: number,
  update: (block: ReplyBlock) => ReplyBlock
): AssistantMessage => {
  const block = reply.blocks[index]
  if (!block) {
    return reply
  }
  const blocks = [...reply.blocks]
  blocks[index] = update(block)
  return { ...reply, blocks }
}

/**
 * 一次流式回复的临时状态：事件里的内容块 index 到回复块下标的映射，
 * 以及正在流式拼参数的搜索工具调用（标准工具的参数是 input_json_delta 拼出来的）。
 */
export type StreamState = {
  /** 事件 index → 回复里的块下标 */
  indexes: Map<number, number>
  /** 事件 index → 已收到的 JSON 片段（仅标准搜索工具） */
  partialInput: Map<number, string>
}

/** @returns 一次性流式状态；每次请求新建一份 */
export const createStreamState = (): StreamState => ({
  indexes: new Map(),
  partialInput: new Map(),
})

/** 把标准搜索工具拼好的参数还原成内部的 search 动作 */
const toSearchInput = (json: string): ServerToolUseBlock['input'] | null => {
  try {
    const parsed: unknown = JSON.parse(json)
    if (typeof parsed !== 'object' || parsed === null) {
      return null
    }
    const query = (parsed as { query?: unknown }).query
    return { action: 'search', queries: typeof query === 'string' && query ? [query] : [] }
  } catch {
    return null
  }
}

/**
 * 把一个流式事件合并进回复：只追加可识别的内容块，用本次请求的临时索引映射处理增量。
 * 跳过的块不占位；续写直接追加到已有内容之后，message_delta 更新结束原因与累计用量。
 */
export const applyEvent = (
  reply: AssistantMessage,
  event: MessageStreamEvent,
  now: number,
  state: StreamState
): AssistantMessage => {
  const next: AssistantMessage =
    reply.status === 'streaming' ? reply : { ...reply, status: 'streaming' }
  switch (event.type) {
    case 'message_start':
      return { ...next, usage: event.message.usage ?? next.usage }
    case 'content_block_start': {
      state.indexes.delete(event.index)
      state.partialInput.delete(event.index)
      const block = toReplyBlock(event.content_block, now)
      if (!block) {
        // 客户端工具内容不保存；未完成的工具往返也不能作为续写前缀。
        return event.content_block.type === 'tool_use' ? { ...next, prefix: false } : next
      }
      // 标准搜索工具的参数在 start 时是空的，标记它接着收 input_json_delta
      if (block.type === 'server_tool_use' && block.name === 'web_search') {
        state.partialInput.set(event.index, '')
      }
      state.indexes.set(event.index, next.blocks.length)
      return { ...next, blocks: [...next.blocks, block] }
    }
    case 'content_block_delta': {
      const partial = state.partialInput.get(event.index)
      if (partial !== undefined) {
        if (event.delta.type === 'input_json_delta') {
          state.partialInput.set(event.index, partial + event.delta.partial_json)
        }
        return next
      }
      const index = state.indexes.get(event.index)
      if (index === undefined) {
        return next
      }
      const { delta } = event
      return updateBlock(next, index, (block) => {
        if (block.type === 'text' && delta.type === 'text_delta') {
          return { ...block, text: block.text + delta.text }
        }
        if (block.type === 'thinking' && delta.type === 'thinking_delta') {
          return { ...block, thinking: block.thinking + delta.thinking }
        }
        if (block.type === 'thinking' && delta.type === 'signature_delta') {
          return { ...block, signature: (block.signature ?? '') + delta.signature }
        }
        if (block.type === 'text' && delta.type === 'citations_delta') {
          return { ...block, citations: [...(block.citations ?? []), delta.citation] }
        }
        return block
      })
    }
    case 'content_block_stop': {
      const partial = state.partialInput.get(event.index)
      if (partial !== undefined) {
        state.partialInput.delete(event.index)
        const index = state.indexes.get(event.index)
        const input = toSearchInput(partial)
        if (index === undefined) {
          return next
        }
        state.indexes.delete(event.index)
        return input
          ? updateBlock(next, index, (block) =>
              block.type === 'server_tool_use' ? { ...block, input } : block
            )
          : next
      }
      const index = state.indexes.get(event.index)
      if (index === undefined) {
        return next
      }
      state.indexes.delete(event.index)
      return updateBlock(next, index, (block) =>
        block.type === 'thinking' && block.startedAt !== undefined && block.endedAt === undefined
          ? { ...block, endedAt: now }
          : block
      )
    }
    case 'message_delta':
      return {
        ...next,
        stopReason: event.delta.stop_reason,
        stopDetails: event.delta.stop_details,
        usage: event.usage ?? next.usage,
      }
    default:
      return next
  }
}

/**
 * 回复结束：未结束的思考块以当前时间收尾。
 *
 * 安全拒绝（stop_reason: refusal）时**保留**已下发的思考与正文。DeepSeek 协议要求客户端删除已展示的回答
 * （已流式下发的文本无法撤回），本应用按用户要求改为「原样保留 + 输入框上方警示横幅」，
 * 决策与取舍见 .dsh/.project/deepseek-chat-拒答处理/REFUSAL.md。
 * 拒答内容仍不进上下文、不可续写（见 isUsableReply / canContinueReply）。
 */
export const settleReply = (
  reply: AssistantMessage,
  status: Extract<ReplyStatus, 'done' | 'stopped' | 'error'>,
  now: number,
  error?: AssistantMessage['error']
): AssistantMessage => ({
  ...reply,
  status,
  error,
  // refused 供界面判断；stopReason 仍是协议字段（导入的历史只带它，没有 refused）
  ...(reply.stopReason === 'refusal' ? { refused: true } : {}),
  blocks: reply.blocks.map((block): ReplyBlock =>
    block.type === 'thinking' && block.startedAt !== undefined && block.endedAt === undefined
      ? { ...block, endedAt: now }
      : block
  ),
})

/**
 * 该回复是否为服务端拒答。
 * 实时请求由 settleReply 打 refused 标记；导入的历史没有这个字段，只有 stopReason。
 */
export const isRefusedReply = (reply: AssistantMessage): boolean =>
  reply.refused === true || reply.stopReason === 'refusal'

/** 回复里所有文本块拼起来，用于复制与判断是否有回答 */
export const getReplyText = (reply: AssistantMessage) =>
  reply.blocks.map((block) => (block.type === 'text' ? block.text : '')).join('')

/**
 * 只有正常达到输出上限或被停止的回复可续写，报错回复不能续写。
 * 末条限制由调用方判断，拒绝和客户端工具调用不能续写。
 * 本轮含服务端工具调用或结果（含 READ_LINK 和孤立结果块）的回复不能续写。
 * 服务端模板提示不能作为续写前缀。
 */
export const canContinueReply = (reply: AssistantMessage): boolean => {
  if (
    !reply.prefix ||
    reply.stopReason === 'refusal' ||
    reply.stopReason === 'tool_use' ||
    reply.blocks.some(
      (block) =>
        block.type === 'server_tool_use' ||
        block.type === 'web_search_tool_result' ||
        block.type === 'web_fetch_tool_result' ||
        (block.type === 'text' && block.isTemplate)
    )
  ) {
    return false
  }
  return (
    reply.status === 'stopped' ||
    (reply.status === 'done' && reply.stopReason === 'max_tokens')
  )
}

/**
 * 已结束或停止且有回答文本的回复才放进上下文；被安全拒绝的轮次不回传。
 * 服务端模板提示不进入上下文。
 */
const isUsableReply = (message: Message): message is AssistantMessage =>
  message.role === 'assistant' &&
  (message.status === 'done' || message.status === 'stopped') &&
  message.stopReason !== 'refusal' &&
  !message.blocks.some((block) => block.type === 'text' && block.isTemplate) &&
  getReplyText(message) !== ''

/**
 * 有文件时用内容块数组：先文件后文本，文件按 Files API 的 file_id 引用。
 * 本轮若由本机服务代抓了链接正文（linkContext），作为最后一个文本块附在提问之后。
 *
 * @param user 用户消息
 * @param linkContext 代抓到的网页正文（仅本轮，不进历史）
 * @returns 请求里的 user 消息
 */
const toUserParam = ({ content, files }: UserMessage, linkContext?: string): MessageParam => {
  const blocks = toFileBlocks(files)
  if (blocks.length === 0 && !linkContext) {
    return { role: 'user', content }
  }
  const parts: (FileBlockParam | TextBlockParam)[] = [...blocks]
  if (content) {
    parts.push({ type: 'text', text: content })
  }
  if (linkContext) {
    parts.push({ type: 'text', text: linkContext })
  }
  return { role: 'user', content: parts }
}

/**
 * assistant 的内容块按历史与续写场景转换：
 * - 历史思考及其签名不回传；开启思考时续写只保留本轮非空白思考及其签名；
 * - 文本块去掉 citations（服务端忽略）。相邻文本直接拼接，被思考或工具隔开的文本用空行连接；
 *   省略历史思考后仍保留其前后正文的空行；
 * - 工具调用和结果只保留 kind 为 read_link 的块，以及标准搜索工具（web_search）成对的调用与结果；
 *   其他历史工具块不回传；
 * - 阅读链接结果原样回传，保留 signature：服务端解密后将页面拼回该轮提问末尾；
 * - 标准搜索块只在**本轮也声明了该工具**时回传（searchHistory），否则服务端可能拒绝孤立工具块；
 *   成对判定：调用缺结果、结果缺调用都不回传。
 */
const toAssistantParam = (
  { blocks }: AssistantMessage,
  prefix = false,
  thinking = false,
  searchHistory = false
): Extract<MessageParam, { role: 'assistant' }> => {
  const content: AssistantBlockParam[] = []
  // 成功阅读的网页靠签名恢复正文；缺少有效签名时，调用与结果都不回传。
  const unsignedReadLinks = new Set(
    blocks.flatMap((block) =>
      block.type === 'web_fetch_tool_result' &&
      block.kind === 'read_link' &&
      block.content.type === 'web_fetch_result' &&
      !block.signature?.trim()
        ? [block.tool_use_id]
        : []
    )
  )
  // 标准搜索工具（web_search_20250305）的调用与结果必须成对回传：只留调用会被服务端判为缺少结果，
  // 只留结果又缺 tool_use。两个集合都只放双方齐全的 id。
  const searchUseIds = new Set(
    blocks.flatMap((block) =>
      searchHistory && block.type === 'server_tool_use' && block.name === 'web_search'
        ? [block.id]
        : []
    )
  )
  const searchResultIds = new Set(
    blocks.flatMap((block) =>
      block.type === 'web_search_tool_result' && searchUseIds.has(block.tool_use_id)
        ? [block.tool_use_id]
        : []
    )
  )
  /** 正在拼接的文本块；遇到任何非文本块（含不回传的思考块）就结束 */
  let text: TextBlockParam | null = null
  for (const block of blocks) {
    // 空思考不改变续写位置，也不应把两段正文隔开，导致后端额外插入空行。
    if (prefix && block.type === 'thinking' && !block.thinking.trim()) {
      continue
    }
    if (block.type === 'text') {
      if (text) {
        text.text += block.text
      } else {
        const previous = content.at(-1)
        text = {
          type: 'text',
          text: `${previous?.type === 'text' ? '\n\n' : ''}${block.text}`,
        }
        content.push(text)
      }
      continue
    }
    text = null
    if (prefix && thinking && block.type === 'thinking') {
      // 续写保留本轮思考，历史轮次的思考省略。
      const { type, thinking, signature } = block
      content.push({ type, thinking, signature: signature ?? '' })
    } else if (
      block.type === 'server_tool_use' &&
      block.kind === 'read_link' &&
      !unsignedReadLinks.has(block.id)
    ) {
      const { type, id, name, input, kind } = block
      content.push({ type, id, name, input, kind })
    } else if (
      block.type === 'web_fetch_tool_result' &&
      block.kind === 'read_link' &&
      !unsignedReadLinks.has(block.tool_use_id)
    ) {
      content.push(block)
    } else if (
      (block.type === 'server_tool_use' && block.name === 'web_search') ||
      block.type === 'web_search_tool_result'
    ) {
      // 上一轮的搜索结果靠这两个块带给下一轮：只回传正文时模型看不到来源网址，
      // 用户追问「刚才那个链接」就得再搜一次（实测见 SEARCH-GAPS.md）。
      if (block.type === 'server_tool_use') {
        // 只带协议字段：caller 等服务端附带的字段不回传
        const { type, id, name, input, kind } = block
        if (searchResultIds.has(id)) {
          content.push({ type, id, name, input, kind })
        }
      } else if (searchResultIds.has(block.tool_use_id)) {
        content.push(block)
      }
    }
  }
  return {
    role: 'assistant',
    content: content.filter((block) => block.type !== 'text' || block.text !== ''),
  }
}

/** 历史中会进入请求上下文的轮次：提问后紧跟可用回答的才保留 */
export const getContextRounds = (history: Message[]): [UserMessage, AssistantMessage][] => {
  const rounds: [UserMessage, AssistantMessage][] = []
  for (let i = 0; i + 1 < history.length; i++) {
    const [user, reply] = [history[i], history[i + 1]]
    if (user.role === 'user' && isUsableReply(reply)) {
      rounds.push([user, reply])
      i++
    }
  }
  return rounds
}

/** 组装请求时的附加项：都只影响本次请求，不写回会话 */
export type RequestOptions = {
  /** 本轮的系统信息快照（时间、位置等）；模型不支持 latest_reminder 时由调用方留空 */
  latestReminder?: string
  /**
   * 模型是否支持 latest_reminder；false 时历史与本轮都不带该角色
   * （同一个模型不能只去掉一半，历史里遗留下来的快照也必须一起剔除）
   */
  remindable?: boolean
  /**
   * 本机服务代抓到的网页正文（模型不能声明服务端 read_url 工具时用），
   * 作为最后一个文本块拼在本轮提问后面；不进入会话记录。
   */
  linkContext?: string
  /**
   * 历史里是否回传标准搜索工具（web_search_20250305）的调用与结果。
   * 仅当本轮也声明了该工具时为 true：这样模型能接着上一轮的来源回答，不必重复搜索。
   */
  searchHistory?: boolean
}

/**
 * 把会话转成请求的 messages：只保留「提问 + 有回答的回复」成对的轮次，最后接上本轮提问。
 * 失败或没有回答的轮次不进上下文。续写时末尾再带上本轮 assistant。
 *
 * @param history 当前分支上的历史消息
 * @param question 本轮提问
 * @param prefix 续写前缀（原回答），非续写时为 undefined
 * @param thinking 本轮是否开启深度思考，决定续写是否保留本轮思考块
 * @param options 请求的附加项（见 RequestOptions）
 * @returns 请求体的 messages 数组
 */
export const toRequestMessages = (
  history: Message[],
  question: UserMessage,
  prefix?: AssistantMessage,
  thinking = prefix?.thinking ?? false,
  options: RequestOptions = {}
): MessageParam[] => {
  const { latestReminder, remindable = true, linkContext, searchHistory = false } = options
  const messages: MessageParam[] = []
  let previousReminder: string | undefined
  const appendReminder = (reminder: string | undefined) => {
    // 仅在当前分支首次出现或内容变化时插入快照；缺少快照的消息保持原有内容。
    if (remindable && reminder && reminder !== previousReminder) {
      messages.push({ role: 'latest_reminder', content: reminder })
      previousReminder = reminder
    }
  }
  for (const [user, reply] of getContextRounds(history)) {
    // 历史提问没有文字、附件也都没有 serverId 时，提问为空，连同回答一起省略。
    if (!user.content && toFileBlocks(user.files).length === 0) {
      continue
    }
    appendReminder(reply.latestReminder)
    messages.push(toUserParam(user), toAssistantParam(reply, false, false, searchHistory))
  }
  appendReminder(latestReminder)
  messages.push(toUserParam(question, linkContext))
  if (prefix?.prefix) {
    const assistant = toAssistantParam(prefix, true, thinking)
    // 没有非空白正文或有效思考时直接重发原问题，避免服务端拒绝空 Prefill。
    if (
      assistant.content.some(
        (block) =>
          (block.type === 'text' && block.text.trim()) ||
          (block.type === 'thinking' && block.thinking.trim())
      )
    ) {
      messages.push(assistant)
    }
  }
  return messages
}

/** 思考用时（秒），至少 1 秒 */
export const getThinkingSeconds = (startedAt: number, endedAt: number) =>
  Math.max(1, Math.round((endedAt - startedAt) / 1000))
