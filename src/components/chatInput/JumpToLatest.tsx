import { useTranslate } from '../../i18n/index.js'
import { IconChevronDownOutline14 } from '../base/icons.js'
import { Tooltip } from '../base/Tooltip.js'
import { useJumpToLatest } from '../messages/scrollContext.js'
import styles from './JumpToLatest.module.css'

/**
 * 悬浮在输入框上方右侧的「跳到最新」按钮。
 *
 * 显隐完全由消息列表给出的距离判定（离底部超过阈值才出现），因此：
 * 跟随输出时看不到它；用户上翻、或输出被钉在「正文首行贴上边缘」时它会冒出来，
 * 点一下解除冻结、恢复跟随并滚到最新一条的底部。
 *
 * @returns 按钮；不需要跳转时不渲染任何东西（欢迎页没有消息列表，同样不渲染）
 */
export const JumpToLatest = () => {
  const t = useTranslate()
  const { canJump, jumpToLatest } = useJumpToLatest()
  if (!canJump) {
    return null
  }
  return (
    <Tooltip content={t('jumpToLatest')}>
      <button
        type="button"
        className={styles.button}
        aria-label={t('jumpToLatest')}
        onClick={jumpToLatest}
      >
        <IconChevronDownOutline14 />
      </button>
    </Tooltip>
  )
}
