import { useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { getVisibleMessages } from '../../services/chat/branches.js'
import { isRefusedReply } from '../../services/chat/reply.js'
import type { Session } from '../../services/chat/types.js'
import { IconWarningOutline16 } from '../base/icons.js'
import styles from './RefusalBanner.module.css'

/**
 * 已被用户关掉的横幅：sessionId → 当时拒答消息 id 串。
 *
 * 放在模块作用域（不是组件 state）是刻意的：切换会话会卸载本组件，回来后不该又冒出来；
 * 键里带上消息 id 串，于是「关掉旧的、又来了新的拒答」时会重新显示。
 */
const dismissed = new Map<string, string>()

/**
 * 输入框上方的拒答警示横幅。
 *
 * 选「会话级、贴输入框」而不是「每条消息各自一条」：横幅是常驻的持续提醒，不随消息滚走；
 * 逐条重复同一句话反而会盖过回答本身，也让多轮对话里满是红条。逐条信号由回答自身的正文承担。
 *
 * @param session 当前会话；其可见分支上只要有拒答回答就显示
 */
export const RefusalBanner = ({ session }: { session: Session }) => {
  const t = useTranslate()
  // 只用来在「关闭」后触发一次重绘，值本身不参与渲染
  const [, setRevision] = useState(0)
  const signature = getVisibleMessages(session)
    .filter((message) => message.role === 'assistant' && isRefusedReply(message))
    .map((message) => message.id)
    .join(',')
  if (!signature || dismissed.get(session.id) === signature) {
    return null
  }
  return (
    <div className={styles.banner} role="status">
      <span className={styles.icon}>
        <IconWarningOutline16 />
      </span>
      <span className={styles.text}>{t('refusalBanner')}</span>
      <button
        type="button"
        className={styles.close}
        onClick={() => {
          dismissed.set(session.id, signature)
          setRevision((revision) => revision + 1)
        }}
      >
        {t('close')}
      </button>
    </div>
  )
}
