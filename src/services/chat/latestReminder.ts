import { getRegionName, provinces, type UserLocation } from '../location.js'
import type { Locale } from '../settings.js'
import { formatDate } from '../../utils/format.js'
import { translate } from '../../i18n/index.js'

const locationName = (location: UserLocation | null, locale: Locale): string => {
  if (!location) {
    return ''
  }
  if (location.region === 'CN' && locale === 'zh-CN') {
    const province = provinces.find((item) => item.code === location.province)
    const city = province?.cities.find((item) => item.code === location.city)
    return city?.name ?? province?.name ?? getRegionName('CN', locale)
  }
  return getRegionName(location.region, locale)
}

/**
 * 一行日期说明，给不支持 `latest_reminder` 的模型兜底（服务端对它回 400，见 modelCapabilities.ts）。
 *
 * 由 `store.ts` 拼在 system 末尾：一天之内内容不变，既不会天天踩 system 前缀缓存，
 * 也不进入 messages，因此不会污染会话历史或被当成用户说的话。
 *
 * @param locale 界面语言，决定星期与文案语言
 * @param now 当前时间（测试可注入）
 * @returns 形如「当前时间：2026-11-22（星期日），时区 Asia/Shanghai UTC+8」的一行
 */
export const createDateNotice = ({ locale }: { locale: Locale }, now = new Date()): string => {
  // 时区用浏览器本地时区；UTC±H 偏移自己算，避免依赖 Intl 的时区名格式在不同引擎上不一致
  const offsetMinutes = -now.getTimezoneOffset()
  const sign = offsetMinutes >= 0 ? '+' : '-'
  const hours = Math.floor(Math.abs(offsetMinutes) / 60)
  const minutes = Math.abs(offsetMinutes) % 60
  const zone = `${Intl.DateTimeFormat().resolvedOptions().timeZone} UTC${sign}${hours}${
    minutes ? ':' + String(minutes).padStart(2, '0') : ''
  }`
  return translate('systemDateNotice', {
    date: formatDate(now) ?? '',
    weekday: new Intl.DateTimeFormat(locale, { weekday: 'long' }).format(now),
    zone,
  })
}

/** 模型约定的五项信息；日期与星期使用浏览器本地时区，避免 UTC 日期跨日。 */
export const createLatestReminder = (
  { locale, location }: { locale: Locale; location: UserLocation | null },
  now = new Date()
): string => {
  return [
    formatDate(now),
    new Intl.DateTimeFormat(locale, { weekday: 'long' }).format(now),
    locationName(location, locale),
    'Web',
    translate('latestReminderLanguage'),
  ].join(',')
}
