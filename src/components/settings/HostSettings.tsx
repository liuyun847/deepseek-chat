import clsx from 'clsx'
import { useEffect, useState } from 'react'
import { useTranslate, type TranslationKey } from '../../i18n/index.js'
import { useSettings } from '../../services/settings.js'
import type { GroupInfo, InviteInfo, PairInfo } from '../../services/sync/api.js'
import {
  createPhoneHostGroup,
  createPhoneHostInvite,
  isPhoneHostErrorCode,
  phoneHostGroup,
  phoneHostStatus,
  revokePhoneHostDevice,
  setPhoneHostMasterToken,
  setPhoneHostPort,
  startPhoneHost,
  stopPhoneHost,
  type PhoneHostErrorCode,
  type PhoneHostStatus,
} from '../../services/sync/phoneHost.js'
import { requestAutoSync } from '../../services/sync/auto.js'
import { copyText } from '../../utils/clipboard.js'
import { Button } from '../base/Button.js'
import { showToast } from '../base/toastState.js'
import { PairQr } from './PairQr.js'
import { SettingsAdvanced } from './SettingsSection.js'
import { Row, type Status as RowStatus } from './SyncSettings.js'
import styles from './Settings.module.css'
import syncStyles from './SyncSettings.module.css'
import hostStyles from './HostSettings.module.css'

/** 端口合法区间：与原生 HostServer 的校验一致（<1024 要 root，>65535 不合法） */
const PORT_MIN = 1024
const PORT_MAX = 65535
/** 原生侧的默认端口：状态里读不到端口时用它兜底，别显示 0 */
const DEFAULT_PORT = 8788
/** 主口令最短长度：原生拒 <8 位，这里先在本地挡一次，省一个来回 */
const TOKEN_MIN = 8
/** 运行中的状态轮询间隔（毫秒）：请求数一直在涨，用户得看见它真的在干活 */
const STATUS_POLL_MS = 3000

/** 一次桥调用属于哪一项：busy 时按钮与行内提示按它显示「正在…」 */
type HostAction = 'toggle' | 'port' | 'group' | 'invite' | 'token'

/** 桥的错误 code → 文案键；不认识的 code 回落显示原生给的原文（见 describeError） */
const ERROR_KEYS: Record<PhoneHostErrorCode, TranslationKey> = {
  not_running: 'hostErrorNotRunning',
  group_exists: 'hostErrorGroupExists',
  no_group: 'hostErrorNoGroup',
  missing_device: 'hostErrorMissingDevice',
  unknown_device: 'hostErrorUnknownDevice',
  host_self: 'hostErrorHostSelf',
}

/**
 * 校验输入的端口。
 *
 * 用文本框 + inputMode 而不是 type=number：后者的 value 会把非法字符吞成空串，
 * 用户看不出自己刚打了什么；这里按原文判断，非法值一律本地挡下、不发请求。
 *
 * @param input 输入框原文
 * @returns 合法端口；不合法（非数字、越界、空）时 null
 */
const parsePort = (input: string): number | null => {
  const text = input.trim()
  if (!/^\d{1,5}$/.test(text)) {
    return null
  }
  const port = Number(text)
  return port >= PORT_MIN && port <= PORT_MAX ? port : null
}

/**
 * 「手机主机」设置面板：开关主机、改端口、看/复制证书指纹、管组与配对码、设主口令。
 *
 * 只有安卓壳里有 window.__dsHost 时才会被挂载（tab 由 SettingsDialog 按 phoneHostAvailable 决定）。
 * 原生这些调用是**同步阻塞**的（首次开启要生成 RSA 私钥，0.3–1 秒），所以每次都先把 busy
 * 渲染出去、下一轮宏任务再调桥 —— 否则界面上连「正在处理」都来不及画（见 run）。
 */
export const HostSettings = () => {
  const t = useTranslate()
  const deviceId = useSettings((state) => state.syncDeviceId)
  const deviceName = useSettings((state) => state.syncDeviceName)
  // 挂载时读一次状态：桥是同步接口，唯一便宜又准的时机就是这次渲染
  const [initial] = useState<PhoneHostStatus | null>(() => phoneHostStatus())
  const [status, setStatus] = useState<PhoneHostStatus | null>(initial)
  const [busy, setBusy] = useState<HostAction | null>(null)
  const [toggleStatus, setToggleStatus] = useState<RowStatus>(null)
  const [portInput, setPortInput] = useState(() => String(initial?.port || DEFAULT_PORT))
  const [portStatus, setPortStatus] = useState<RowStatus>(null)
  const [tokenInput, setTokenInput] = useState('')
  const [tokenStatus, setTokenStatus] = useState<RowStatus>(null)
  // 组也在挂载时读一次：否则首帧会先画成「还没有组」，再被下面的 effect 改成组面板，肉眼能看见闪一下
  const [group, setGroup] = useState<GroupInfo | null>(() =>
    initial?.running ? phoneHostGroup().group : null
  )
  const [groupName, setGroupName] = useState('')
  const [groupStatus, setGroupStatus] = useState<RowStatus>(null)
  const [invite, setInvite] = useState<InviteInfo | null>(null)
  const [pair, setPair] = useState<PairInfo | null>(null)
  const [pairCopyStatus, setPairCopyStatus] = useState<string | null>(null)
  const [inviteStatus, setInviteStatus] = useState<RowStatus>(null)
  const running = status?.running === true
  const fingerprint = status?.certFingerprint ?? ''
  const hostName = group?.devices.find((device) => device.id === group.hostDeviceId)?.name ?? '—'
  const isHost = group?.hostDeviceId === deviceId

  // 运行中每 3 秒读一次状态：停止后 interval 立刻被清掉（组件卸载时同样清）
  useEffect(() => {
    if (!running) {
      return
    }
    const timer = window.setInterval(() => {
      setStatus(phoneHostStatus())
    }, STATUS_POLL_MS)
    return () => window.clearInterval(timer)
  }, [running])

  // 主机开起来之后读一次组；关掉就清空 —— 主机停了配对码必然是死的，留着会误导
  useEffect(() => {
    if (!running) {
      setGroup(null)
      setInvite(null)
      setPair(null)
      setPairCopyStatus(null)
      setInviteStatus(null)
      setGroupStatus(null)
      return
    }
    const result = phoneHostGroup()
    if (result.ok) {
      setGroup(result.group)
    }
  }, [running])

  /** 重新读一次原生状态：开关机、改端口、建组/移除成员之后调用，让面板立刻与原生对齐 */
  const refreshStatus = () => {
    setStatus(phoneHostStatus())
  }

  /**
   * 把桥返回的错误折成一句人能看懂的话。
   * @param result 桥返回（带 code 与 error）
   * @returns 已知 code 用对应文案；否则用原生原文；两者都没有时一句通用失败
   */
  const describeError = (result: { code: string; error: string }): string => {
    if (isPhoneHostErrorCode(result.code)) {
      return t(ERROR_KEYS[result.code])
    }
    return result.error || t('hostErrorFailed')
  }

  /**
   * 执行一次桥调用。
   *
   * 原生侧是同步阻塞的：直接调用会卡在同一帧里，busy 状态根本没机会渲染。所以先把 busy
   * 提交出去，下一轮宏任务再真正调桥；同一时刻只允许一个调用（并发会让两条状态互相覆盖）。
   *
   * @param action 这次调用属于哪一项
   * @param call 真正的桥调用，里面自己更新状态与提示
   */
  const run = (action: HostAction, call: () => void) => {
    if (busy) {
      return
    }
    setBusy(action)
    window.setTimeout(() => {
      try {
        call()
      } finally {
        setBusy(null)
      }
    }, 0)
  }

  const onToggle = () => {
    run('toggle', () => {
      setToggleStatus(null)
      const next = running ? stopPhoneHost() : startPhoneHost()
      if (!next) {
        setToggleStatus({ text: t('hostErrorFailed'), error: true })
        showToast({ key: 'hostErrorFailed', type: 'error' })
        return
      }
      setStatus(next)
      // 端口可能因为失败没变：输入框跟着原生回报的值走，别让用户以为自己改成功了
      setPortInput(String(next.port || DEFAULT_PORT))
      if (next.error) {
        setToggleStatus({ text: next.error, error: true })
        showToast({ key: 'hostErrorFailedWith', params: { message: next.error }, type: 'error' })
        return
      }
      showToast({ key: next.running ? 'hostStarted' : 'hostStoppedToast' })
      if (next.running) {
        // 主机刚开起来：让本机数据进去、让别的手机能拉到（阶段 4 的「本机数据 ↔ 主机」）
        requestAutoSync(600)
      }
    })
  }

  const onSavePort = () => {
    const port = parsePort(portInput)
    if (port === null) {
      setPortStatus({ text: t('hostPortRange'), error: true })
      return
    }
    run('port', () => {
      setPortStatus(null)
      const next = setPhoneHostPort(port)
      if (!next) {
        setPortStatus({ text: t('hostErrorFailed'), error: true })
        showToast({ key: 'hostErrorFailed', type: 'error' })
        return
      }
      setStatus(next)
      setPortInput(String(next.port || DEFAULT_PORT))
      if (next.error) {
        setPortStatus({ text: next.error, error: true })
        showToast({ key: 'hostPortFailed', params: { message: next.error }, type: 'error' })
        return
      }
      setPortStatus({ text: t('hostPortSaved') })
      showToast({ key: 'hostPortSaved' })
    })
  }

  /**
   * 保存或清除主口令（空串 = 清除）。
   * @param token 口令原文；空串表示清除
   * @param done 成功后的提示键
   */
  const saveToken = (token: string, done: TranslationKey) => {
    run('token', () => {
      setTokenStatus(null)
      // 口令只经桥交给原生：页面不留存、不写 localStorage，成功后就清空输入框
      const next = setPhoneHostMasterToken(token)
      if (!next) {
        setTokenStatus({ text: t('hostErrorFailed'), error: true })
        showToast({ key: 'hostErrorFailed', type: 'error' })
        return
      }
      setStatus(next)
      if (next.error) {
        setTokenStatus({ text: next.error, error: true })
        showToast({ key: 'hostErrorFailedWith', params: { message: next.error }, type: 'error' })
        return
      }
      setTokenInput('')
      setTokenStatus({ text: t(done) })
      showToast({ key: done })
    })
  }

  const onSaveToken = () => {
    if (tokenInput.length < TOKEN_MIN) {
      setTokenStatus({ text: t('hostTokenTooShort'), error: true })
      return
    }
    saveToken(tokenInput, 'hostTokenSaved')
  }

  const onCreateGroup = () => {
    run('group', () => {
      setGroupStatus(null)
      const result = createPhoneHostGroup(deviceId, deviceName, groupName.trim())
      // 组状态（groupId / 成员数）也在原生状态里，建完再读一次让两边对齐
      refreshStatus()
      if (!result.ok || !result.group) {
        setGroupStatus({ text: describeError(result), error: true })
        return
      }
      setGroup(result.group)
      setInvite(result.invite)
      setPair(result.pair)
      setPairCopyStatus(null)
      setGroupStatus({ text: t('syncGroupCreated') })
      showToast({ key: 'syncGroupCreated' })
      // 建完组立刻把本机数据搬进主机：别的手机扫码加入后马上就能看到会话
      requestAutoSync(300)
    })
  }

  const onRefreshGroup = () => {
    run('group', () => {
      setGroupStatus(null)
      refreshStatus()
      const result = phoneHostGroup()
      if (!result.ok) {
        setGroupStatus({ text: describeError(result), error: true })
        return
      }
      setGroup(result.group)
    })
  }

  const onRevoke = (target: string) => {
    run('group', () => {
      setGroupStatus(null)
      const result = revokePhoneHostDevice(target)
      refreshStatus()
      if (!result.ok || !result.group) {
        setGroupStatus({ text: describeError(result), error: true })
        return
      }
      setGroup(result.group)
      setGroupStatus({ text: t('syncGroupRevoked') })
      showToast({ key: 'syncGroupRevoked' })
    })
  }

  const onInvite = () => {
    run('invite', () => {
      setInviteStatus(null)
      const result = createPhoneHostInvite()
      refreshStatus()
      if (!result.ok || !result.invite) {
        setInviteStatus({ text: describeError(result), error: true })
        showToast({ key: 'hostInviteFailed', type: 'error' })
        return
      }
      setInvite(result.invite)
      setPair(result.pair)
      setPairCopyStatus(null)
    })
  }

  /** 复制配对串（整条 deepseek-sync://…）：给没摄像头的设备、给远程协助，也方便人核对 */
  const onCopyPair = () => {
    const uri = pair?.uri
    if (!uri) {
      setPairCopyStatus(t('syncPairCopyFailed'))
      return
    }
    void copyText(uri).then((ok) => {
      setPairCopyStatus(ok ? t('syncPairCopied') : t('syncPairCopyFailed'))
    })
  }

  /** 指纹是抄给别的设备用的：成功/失败都 toast，省得用户盯着按钮猜 */
  const onCopyFingerprint = () => {
    if (!fingerprint) {
      showToast({ key: 'syncTlsCopyEmpty', type: 'error' })
      return
    }
    void copyText(fingerprint).then((ok) => {
      showToast(ok ? { key: 'syncTlsCopied' } : { key: 'syncTlsCopyFailed', type: 'error' })
    })
  }

  const toggleBusy = busy === 'toggle'
  /** 状态那一行：忙时先说「正在开启/关闭」，否则是运行中/已停止/读不到 */
  const stateText = toggleBusy
    ? t(running ? 'hostStopping' : 'hostStarting')
    : status
      ? running
        ? t('hostRunning', { port: status.port, requests: status.requests })
        : t('hostStopped')
      : t('hostStatusUnknown')
  /** 按钮上的字：忙时也是这两句，用户点完立刻有反馈 */
  const toggleLabel = toggleBusy
    ? t(running ? 'hostStopping' : 'hostStarting')
    : t(running ? 'hostStop' : 'hostStart')
  /**
   * 状态那一条的红色错误：本次动作失败优先；否则是原生报的上次启动失败
   * （例如「端口 8788 已被占用」—— 它落在状态里，轮询读得到，不挂在某次点击上）。
   */
  const stateError: RowStatus =
    toggleStatus ?? (!running && status?.error ? { text: status.error, error: true } : null)

  return (
    <div className={syncStyles.sync} data-ds-host-panel>
      <Row
        className={syncStyles.groupRow}
        label={t('hostToggleLabel')}
        description={stateText}
        status={stateError}
        action={
          <div className={syncStyles.groupPanel}>
            <Button
              variant={running ? 'outlined' : 'primary'}
              size="m"
              className={styles.cellButton}
              disabled={busy !== null}
              onClick={onToggle}
            >
              {toggleLabel}
            </Button>
            <div className={syncStyles.hint}>
              {busy && !toggleBusy ? t('hostBusyHint') : t('hostToggleDescription')}
            </div>
          </div>
        }
      />
      {/* 组与配对码只归「运行中的主机」管：建组、出码、移除成员都走原生桥，主机没开就没有
          可管的东西；浏览器里没有桥（running 恒为 false）因此这两行根本不渲染 ——
          合并页里「同步组 / 配对码」于是只在下面的同步区出现一次（缺陷 F2 的去重）。 */}
      {running ? (
        <>
        <Row
          className={syncStyles.groupRow}
          label={t('syncGroupLabel')}
          description={group ? `${group.groupName} · ${group.groupId}` : t('hostGroupDescription')}
          status={groupStatus}
          action={
            <div className={syncStyles.groupPanel}>
              {group ? (
                <>
                  <div className={syncStyles.groupMeta}>
                    <span>
                      {t('syncGroupHost')}: {hostName}
                    </span>
                    <span>
                      {t('syncGroupMembers')}: {group.devices.length}
                    </span>
                  </div>
                  <ul className={syncStyles.memberList}>
                    {group.devices.map((device) => (
                      <li key={device.id} className={syncStyles.member}>
                        <span className={syncStyles.memberName}>{device.name}</span>
                        {device.id === group.hostDeviceId ? (
                          <span className={syncStyles.badge}>{t('syncGroupHost')}</span>
                        ) : null}
                        {device.id === deviceId ? (
                          <span className={syncStyles.badge}>{t('syncGroupThisDevice')}</span>
                        ) : null}
                        {isHost && device.id !== group.hostDeviceId && device.id !== deviceId ? (
                          <button
                            type="button"
                            className={syncStyles.memberRemove}
                            disabled={busy !== null}
                            onClick={() => onRevoke(device.id)}
                          >
                            {t('syncGroupRemove')}
                          </button>
                        ) : null}
                      </li>
                    ))}
                  </ul>
                </>
              ) : null}
              <div className={clsx(syncStyles.field, hostStyles.mediumField)}>
                {group ? null : (
                  <input
                    className={syncStyles.input}
                    value={groupName}
                    placeholder={t('hostGroupNamePlaceholder')}
                    aria-label={t('hostGroupNamePlaceholder')}
                    maxLength={40}
                    spellCheck={false}
                    onChange={(event) => setGroupName(event.target.value)}
                    onKeyDown={(event) => {
                      if (event.key === 'Enter' && running && busy === null) {
                        onCreateGroup()
                      }
                    }}
                  />
                )}
                {group ? null : (
                  <Button
                    size="m"
                    className={styles.cellButton}
                    disabled={!running || busy !== null}
                    onClick={onCreateGroup}
                  >
                    {t('syncGroupCreate')}
                  </Button>
                )}
                <Button
                  variant="outlined"
                  size="m"
                  className={styles.cellButton}
                  disabled={!running || busy !== null}
                  onClick={onRefreshGroup}
                >
                  {t('syncGroupRefresh')}
                </Button>
              </div>
            </div>
          }
        />
        <Row
          className={syncStyles.groupRow}
          label={t('hostPairLabel')}
          description={t('hostPairDescription')}
          status={inviteStatus}
          action={
            <div className={syncStyles.groupPanel}>
              <div className={syncStyles.field}>
                <Button
                  size="m"
                  className={styles.cellButton}
                  disabled={!running || !group || busy !== null}
                  onClick={onInvite}
                >
                  {t('syncGroupInvite')}
                </Button>
              </div>
              {pair && invite ? (
                <PairQr
                  pair={pair}
                  expiresAt={invite.expiresAt}
                  busy={busy !== null}
                  onCopy={onCopyPair}
                  onRefresh={onInvite}
                  copyStatus={pairCopyStatus}
                />
              ) : null}
              {invite && !pair ? (
                <div className={syncStyles.invite}>
                  {t('syncGroupInviteHint', {
                    code: invite.code,
                    time: new Date(invite.expiresAt).toLocaleTimeString(),
                  })}
                </div>
              ) : null}
              {group ? null : <div className={syncStyles.hint}>{t('hostPairNeedsGroup')}</div>}
            </div>
          }
        />
        </>
      ) : null}

      {/* 端口、证书指纹、主口令是「配错就整片不可用」的技术细节：默认收起，
          日常只留开关、组与配对码。 */}
      <SettingsAdvanced>
        <Row
          className={syncStyles.groupRow}
          label={t('hostPortLabel')}
          description={running ? t('hostPortDescriptionRestart') : t('hostPortDescription')}
          status={portStatus}
          action={
            <div className={clsx(syncStyles.field, hostStyles.portField)}>
              <input
                className={syncStyles.input}
                inputMode="numeric"
                value={portInput}
                placeholder={String(DEFAULT_PORT)}
                aria-label={t('hostPortLabel')}
                spellCheck={false}
                autoComplete="off"
                onChange={(event) => setPortInput(event.target.value)}
                onKeyDown={(event) => {
                  if (event.key === 'Enter' && busy === null) {
                    onSavePort()
                  }
                }}
              />
              <Button
                size="m"
                className={styles.cellButton}
                disabled={busy !== null}
                onClick={onSavePort}
              >
                {t('hostSave')}
              </Button>
            </div>
          }
        />
        <Row
          className={syncStyles.groupRow}
          label={t('hostCertLabel')}
          description={t('hostCertDescription')}
          action={
            <div className={syncStyles.field}>
              <code className={syncStyles.fingerprint} data-ds-host-fingerprint>
                {fingerprint || t('hostCertNone')}
              </code>
              <Button
                variant="outlined"
                size="m"
                className={styles.cellButton}
                disabled={!fingerprint}
                onClick={onCopyFingerprint}
              >
                {t('syncTlsCopy')}
              </Button>
            </div>
          }
        />
        <Row
          className={syncStyles.groupRow}
          label={t('hostTokenLabel')}
          description={t('hostTokenDescription')}
          status={tokenStatus}
          action={
            <div className={syncStyles.groupPanel}>
              <div className={clsx(syncStyles.field, hostStyles.mediumField)}>
                <input
                  type="password"
                  className={syncStyles.input}
                  value={tokenInput}
                  placeholder={t('hostTokenPlaceholder')}
                  aria-label={t('hostTokenLabel')}
                  autoComplete="off"
                  spellCheck={false}
                  maxLength={64}
                  onChange={(event) => setTokenInput(event.target.value)}
                  onKeyDown={(event) => {
                    if (event.key === 'Enter' && busy === null) {
                      onSaveToken()
                    }
                  }}
                />
                <Button
                  size="m"
                  className={styles.cellButton}
                  disabled={busy !== null}
                  onClick={onSaveToken}
                >
                  {t('hostSave')}
                </Button>
                <Button
                  variant="outlined"
                  size="m"
                  className={styles.cellButton}
                  disabled={busy !== null || !status?.tokenRequired}
                  onClick={() => saveToken('', 'hostTokenCleared')}
                >
                  {t('hostClear')}
                </Button>
              </div>
              <div className={syncStyles.hint}>
                {t(status?.tokenRequired ? 'hostTokenSet' : 'hostTokenUnset')}
              </div>
            </div>
          }
        />
      </SettingsAdvanced>
    </div>
  )
}
