import type { ReactNode } from 'react'
import { useTranslate } from '../../i18n/index.js'
import styles from './Settings.module.css'

/**
 * 「设备与同步」合并页的分区标题。
 *
 * 为什么需要它：合并之前这是两个导航项（多端同步 / 手机主机），合并后两块内容上下堆叠，
 * 没有标题时用户看到的是一串没有归属的行 —— 上半的「端口」「证书指纹」属于本机主机，
 * 下半的「同步服务地址」「上次同步」属于同步，两者语义不同却长得一样。
 *
 * @param label 分区标题（已翻译）
 * @param description 可选的副标题：一句话说明这一段管什么
 */
export const SettingsSectionTitle = ({
  label,
  description,
}: {
  label: string
  description?: string
}) => (
  <div className={styles.sectionHead}>
    <div className={styles.sectionTitle}>{label}</div>
    {description ? <div className={styles.sectionDescription}>{description}</div> : null}
  </div>
)

/**
 * 「高级」折叠区：把技术细节（服务地址、证书指纹、端口、口令）默认收起。
 *
 * 为什么用原生 details/summary：折叠状态、键盘操作与屏幕阅读器的展开/收起语义都是浏览器
 * 自带的，不需要额外 state；也不需要给设置弹窗再加一层「记住展开状态」的持久化。
 * 设置页里这些值的共同点是「配错就整片不可用」，正常用户只在同源默认配置下用不到它们。
 *
 * @param children 被收起的内容（一般是一组 Row）
 */
export const SettingsAdvanced = ({ children }: { children: ReactNode }) => {
  const t = useTranslate()
  return (
    <details className={styles.advanced} data-ds-advanced>
      <summary className={styles.advancedSummary}>{t('settingsAdvanced')}</summary>
      <div className={styles.advancedBody}>{children}</div>
    </details>
  )
}
