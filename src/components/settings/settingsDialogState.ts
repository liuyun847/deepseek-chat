import { create } from 'zustand'
import { isLocalService } from '../../services/localService.js'
import { useSettings } from '../../services/settings.js'

/**
 * 设置弹窗的分组：通用设置 / 系统提示词 / 多端同步 / 手机主机 / 数据管理。
 *
 * host 只有安卓壳里才会出现在 tab 列表里（浏览器里没有原生主机，见 phoneHostAvailable）。
 */
export type SettingsSection = 'general' | 'prompts' | 'sync' | 'host' | 'data'

/** 设置弹窗：侧边栏底部、没有 API Key 时的操作与 401 提示都可以打开；section 为打开时选中的分组 */
export const useSettingsDialog = create(() => ({
  open: false,
  section: 'general' as SettingsSection,
}))

export const openSettings = (section: SettingsSection) =>
  useSettingsDialog.setState({ open: true, section })

export const closeSettings = () => useSettingsDialog.setState({ open: false })

/**
 * 没有 API Key 时打开设置并选中 API Key 所在的「数据管理」，返回是否已有 Key。
 * 由本机服务托管本页时 key 在服务端，浏览器不填也算就绪。
 */
export const ensureApiKey = () => {
  if (useSettings.getState().apiKey || isLocalService()) {
    return true
  }
  openSettings('data')
  return false
}
