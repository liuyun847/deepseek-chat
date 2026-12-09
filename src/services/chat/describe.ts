import { isTranslationKey, translate } from '../../i18n/index.js'
import { classifyStatus } from '../api/errors.js'
import { LOCAL_SERVICE_NOTICE_KEYS, isLocalService } from '../localService.js'
import { isRefusedReply } from './reply.js'
import type { AssistantMessage } from './types.js'

export type Notice = {
  text: string
  /** 模板答复使用正文样式；其余统一为红色错误提示。 */
  presentation?: 'response'
  /** 需要用户处理的问题附带的操作 */
  action?: 'apiKey' | 'topUp'
}

const getTemplateText = (reply: AssistantMessage) =>
  reply.blocks
    .map((block) => (block.type === 'text' && block.isTemplate ? block.text : ''))
    .join('')

/** 回复出错或未正常结束时展示的提示 */
export const describeReply = (reply: AssistantMessage): Notice | null => {
  if (reply.status === 'error' && reply.error) {
    const { kind, status, localMessage } = reply.error
    // 导入的历史可能来自不同版本；不识别的文案沿用保存时的原文。
    const message =
      localMessage && isTranslationKey(localMessage.key)
        ? translate(localMessage.key, localMessage.params)
        : reply.error.message
    // 本机服务自身的问题（服务停了、没配 key）：文案已写明怎么修，
    // 别让下面的状态码分类把它改写成「服务繁忙」
    if (localMessage && LOCAL_SERVICE_NOTICE_KEYS.includes(localMessage.key)) {
      return { text: message }
    }
    // 历史补传错误刷新后仍需说明原因，恢复沿用附件卡片或重新生成。
    if (kind === 'upload') {
      return { text: message || translate('uploadFileStatusFailed') }
    }
    if (kind === 'network') {
      return { text: translate('commonNetworkErrorToast') }
    }
    switch (classifyStatus(status)) {
      case 'unauthorized':
        // 走本机服务时 key 在服务端，401 说明服务端那份失效了，跳去设置里改没有意义
        return isLocalService()
          ? { text: translate('localServiceKeyRejected') }
          : { text: translate('replyInvalidApiKey'), action: 'apiKey' }
      case 'insufficientBalance':
        return { text: translate('replyInsufficientBalance'), action: 'topUp' }
      case 'rateLimited':
        return { text: translate('replyRateLimited') }
      case 'serverBusy':
        return { text: translate('completionServerBusyToast') }
      default:
        return message ? { text: message } : null
    }
  }
  const template = getTemplateText(reply)
  // 归档不带结构化错误，错误文案保存在模板中，仍按错误提示展示。
  if (reply.status === 'error' && template) {
    return { text: template }
  }
  if (isRefusedReply(reply)) {
    // 拒答正文已保留（见 reply.ts 的 settleReply），不再用模板作答覆盖真实输出；
    // 旧归档里被协议丢弃的回答只剩模板，依旧按正文展示，免得导入后一片空白。
    const kept = reply.blocks.some(
      (block) => block.type === 'text' && !block.isTemplate && block.text.trim() !== ''
    )
    if (kept) {
      return null
    }
    return template
      ? { text: template, presentation: 'response' }
      : { text: translate('replyRefused'), presentation: 'response' }
  }
  if (template) {
    return { text: template, presentation: 'response' }
  }
  // 正常结束但撞上输出上限：正文被截断，提示可以接着补（此时底部会显示「继续生成」）
  if (reply.status === 'done' && reply.stopReason === 'max_tokens') {
    return { text: translate('replyMaxTokensTruncated') }
  }
  return null
}
