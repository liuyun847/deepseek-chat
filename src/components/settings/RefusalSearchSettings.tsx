import clsx from 'clsx'
import { useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import {
  DEFAULT_SEARCH_ENDPOINT,
  setRefusalSearchRetry,
  setSearchRetryApiKey,
  setSearchRetryEndpoint,
  useSettings,
} from '../../services/settings.js'
import { isThirdPartySearchConfigured } from '../../services/search.js'
import { Button } from '../base/Button.js'
import { SettingsAdvanced } from './SettingsSection.js'
import styles from './Settings.module.css'

/**
 * 设置项：服务端拒答（stop_reason: refusal）后自动用第三方搜索重试。
 *
 * 为什么默认关闭：重试会真的花第三方搜索额度，并且会多出一条回答（新版本），
 * 属于「用户明确想要」才该做的事，不该替所有人默认打开。
 *
 * key 与端点收进「高级」折叠区：内置 key 存在时普通用户根本不用碰它们，
 * 而配错端点会让重试静默失效 —— 这种技术细节不该出现在一眼能看全的设置列表里。
 */
export const RefusalSearchSettings = () => {
  const t = useTranslate()
  const enabled = useSettings((state) => state.refusalSearchRetry)
  // 输入框用本地状态、失焦时提交：每敲一个字符就写 localStorage 会把「设置最后修改时间」刷成噪音
  const [endpoint, setEndpoint] = useState(() => useSettings.getState().searchRetryEndpoint)
  const [apiKey, setApiKey] = useState(() => useSettings.getState().searchRetryApiKey ?? '')
  const configured = isThirdPartySearchConfigured()
  return (
    <>
      <div className={clsx(styles.cell, styles.row)}>
        <div className={styles.text}>
          <div className={styles.label}>{t('settingsRefusalSearchRetry')}</div>
          <div className={styles.description}>
            {configured
              ? t('settingsRefusalSearchRetryDescription')
              : t('settingsRefusalSearchRetryMissingKey')}
          </div>
        </div>
        <Button
          variant={enabled ? 'primary' : 'outlined'}
          size="m"
          aria-pressed={enabled}
          onClick={() => setRefusalSearchRetry(!enabled)}
        >
          {t(enabled ? 'settingsRefusalSearchRetryOn' : 'settingsRefusalSearchRetryOff')}
        </Button>
      </div>
      <SettingsAdvanced>
        <div className={styles.cell}>
          <label className={styles.fieldLabel} htmlFor="refusal-search-endpoint">
            {t('settingsRefusalSearchEndpoint')}
          </label>
          <input
            id="refusal-search-endpoint"
            className={styles.fieldInput}
            type="url"
            value={endpoint}
            placeholder={DEFAULT_SEARCH_ENDPOINT}
            onChange={(event) => setEndpoint(event.target.value)}
            onBlur={() => setSearchRetryEndpoint(endpoint)}
          />
        </div>
        <div className={styles.cell}>
          <label className={styles.fieldLabel} htmlFor="refusal-search-key">
            {t('settingsRefusalSearchKey')}
          </label>
          <input
            id="refusal-search-key"
            className={styles.fieldInput}
            type="password"
            autoComplete="off"
            value={apiKey}
            onChange={(event) => setApiKey(event.target.value)}
            onBlur={() => setSearchRetryApiKey(apiKey)}
          />
        </div>
      </SettingsAdvanced>
    </>
  )
}
