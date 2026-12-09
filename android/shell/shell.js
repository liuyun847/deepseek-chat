/**
 * WebView 壳注入页面的补丁脚本。
 *
 * 怎么进页面：MainActivity.serveAsset 供 index.html 时，把
 * <script src="/shell.js" data-ds-shell></script> 插到 <head> 最前面 —— 经典同步脚本，
 * 一定先于 defer 的主包执行，所以首帧就能用上下面的 polyfill。onPageFinished 里还有一次
 * evaluateJavascript 注入作为兜底；本文件顶部有 window.__dsShell 闸门，重复执行直接返回。
 *
 * 放在独立文件而不是 Java 字符串常量里，一是省掉大量转义、二是这段 JS 可以单独读改。
 * 构建时由 tools/build-apk.ps1 从 android/shell/ 拷进 APK 的 assets/shell.js ——
 * 它不参与前端构建，dist/index.html 里也没有它（网页形态下没有这个文件，只有壳里才有）。
 *
 * 六件事，前四件都是 WebView 缺浏览器那一层能力、页面里补不了：
 *
 *   1. 返回键：前端是单页应用、没有 history 路由，系统返回键无从判断"该关哪个界面"。
 *      这里给原生一个 window.__dsBack()，从离用户最近的一层往外回退，返回 true 表示这次
 *      按键已被页面消费、false 表示页面没有可回退的层级（原生再决定 goBack 还是退出）：
 *        下拉浮层（Select 的 listbox、Menu 菜单）→ 弹窗（设置 / 导入覆盖 / 删除确认）→
 *        移动端抽屉（会话列表）→ 移动端会话详情页回会话列表
 *      只借页面自己的入口（派发与真实按键等效的 Esc、点前端自己的遮罩或按钮）改状态，
 *      不碰业务代码；判断不出可回退的层级时一律返回 false，绝不接管。
 *
 *   2. 旧 WebView 的运行时兜底：前端 bundle 的编译目标是 chrome >= 105（见
 *      rspack.config.ts 的 targets），只降语法、不注入 API polyfill，而本机雷电 9 的
 *      WebView 是 Chromium 91，缺下面这些方法（补丁必须在主包之前就位，原因见上）：
 *        Array.prototype.at   （ES2022 / Chrome 92）Modal 用它判断「谁在最上层」，缺了就在
 *                             keydown 处理器里抛 TypeError —— Esc 发出去却关不掉弹窗
 *        Object.hasOwn        （ES2022 / Chrome 93）App 渲染会话时用它判断 sessionCache
 *                             里有没有该 id，缺了会话页直接白屏
 *        String.prototype.at  （ES2022 / Chrome 92）与 Array 的 at 同一份实现
 *        Array.prototype.toReversed（ES2023 / Chrome 110）发送消息取上下文轮次时调用，
 *                             缺了发送流程在 prepareFiles 里抛 TypeError（界面只显示"上传失败"）
 *        Array.prototype.toSorted  （ES2023 / Chrome 110）导入历史解析消息树时调用，
 *                             缺了导入直接失败（「文件导入失败」）
 *      全部只在缺失时补，语义与标准一致（复制而非原地改，比较器与稳定排序保持一致）；
 *      现代 WebView 上一行都不执行。源码侧也同步改成 slice/sort 写法（见 store.ts、
 *      toLocal.ts），这一层只是给已经装了旧包、或者以后新代码再踩坑留的兜底。
 *
 *   3. 自签证书指纹桥：同步服务用自己的自签证书时，WebView 在 TLS 阶段就会拒绝它，
 *      只认「本机固定过的 SHA-256」（MainActivity.onReceivedSslError）。页面没法直接把值
 *      塞进那个字段，得走桥：window.__dsSync.setTlsPin(指纹) → __DS_BRIDGE__.setSyncTlsPin
 *      → 写 SharedPreferences（进程重启后仍然有效）。见下面「自签证书指纹」一节。
 *
 *   4. 扫码配对：页面点「扫描二维码」时调起原生 ScanActivity，把扫到的**原始串**回给页面
 *      （window.__dsScan.start() → __DS_BRIDGE__.startScan() → 原生 → onResult(json)）。
 *      原生只负责「把像素变成字符串」，解析与校验全在页面侧的唯一解析器里
 *      （src/services/sync/pairing.ts）。见下面「扫码配对」一节。
 *
 *   5. 导出下载：设置里「导出全部对话」是 {URL.createObjectURL → <a download> → click()}。
 *      这个流程在浏览器里由下载管理器接管，WebView 没有下载管理器，点了什么都不会发生
 *      （DownloadListener 也拿不到 blob: 的内容 —— 它只活在渲染进程里）。
 *      所以这里在捕获阶段拦下带 download 属性的 blob: 链接，自己 fetch 出内容，
 *      读成 base64 交给原生走系统文件选择器落盘。
 *
 *   6. 手机当数据主机（阶段 1）：把原生 startHost/stopHost/getHostStatus 包成
 *      window.__dsHost（start/stop/status 三个方法，返回状态对象而不是 JSON 字符串）。
 *      阶段 1 没有正式开关界面（开关暂时靠 adb intent extra 或这个对象），阶段 2 的设置页
 *      直接调它。见下面「手机当数据主机」一节。
 */
(function () {
  if (window.__dsShell) return
  window.__dsShell = true

  // ── 旧 WebView 的运行时兜底（文件头第 2 条）────────────────────────────────

  /** 补 ES2022 的 at()：只在缺失时定义，负索引、越界语义与标准一致 */
  var defineAt = function (proto) {
    if (typeof proto.at === 'function') return
    Object.defineProperty(proto, 'at', {
      configurable: true,
      writable: true,
      value: function (index) {
        var length = this.length || 0
        var i = Math.trunc(Number(index)) || 0
        if (i < 0) i += length
        return i < 0 || i >= length ? undefined : this[i]
      },
    })
  }
  defineAt(Array.prototype)
  defineAt(String.prototype)

  if (typeof Object.hasOwn !== 'function') {
    Object.defineProperty(Object, 'hasOwn', {
      configurable: true,
      writable: true,
      value: function (object, key) {
        if (object === null || object === undefined) {
          throw new TypeError('Cannot convert undefined or null to object')
        }
        return Object.prototype.hasOwnProperty.call(Object(object), key)
      },
    })
  }

  /** 补 ES2023 的 toReversed()：返回倒序副本，原数组不动（slice 复制后再 reverse） */
  if (typeof Array.prototype.toReversed !== 'function') {
    Object.defineProperty(Array.prototype, 'toReversed', {
      configurable: true,
      writable: true,
      value: function () {
        return Array.prototype.slice.call(this).reverse()
      },
    })
  }

  /**
   * 补 ES2023 的 toSorted()：返回排序副本，原数组不动。
   * sort 自 ES2019 起就要求稳定排序，比较器参数与结果顺序与原生 toSorted 一致；
   * 不传比较器时等价于默认字典序排序（与原生相同）。
   */
  if (typeof Array.prototype.toSorted !== 'function') {
    Object.defineProperty(Array.prototype, 'toSorted', {
      configurable: true,
      writable: true,
      value: function (compare) {
        return Array.prototype.slice.call(this).sort(compare)
      },
    })
  }

  // ── 自签证书指纹（HTTPS 同步的证书固定）───────────────────────────────────
  //
  // 原生侧（MainActivity）那两个方法本来就有：
  //   setSyncTlsPin(fingerprint)  规范化（去冒号/空格、转小写）后写 SharedPreferences "dsapp"/"sync_tls_pin"
  //   getSyncTlsPin()            读当前内存值（onCreate 时从同一份 prefs 载入）
  // 这里只做三件事：能力探测、输入兜底校验、异常吞掉（桥不在时页面不能因此报错）。
  //
  // 为什么还要包一层而不是让页面直接调 __DS_BRIDGE__：页面侧（src/services/sync/tls.ts）
  // 只认 window.__dsSync，浏览器里这个对象不存在 → 所有调用变成「不可用」静默跳过，
  // 不必到处写「有没有原生桥」的判断。

  var tlsBridge = window.__DS_BRIDGE__
  var tlsBridgeAvailable = !!(tlsBridge && typeof tlsBridge.setSyncTlsPin === 'function')

  window.__dsSync = {
    available: tlsBridgeAvailable,

    /** 读本机固定的指纹（小写十六进制，默认槽）；桥不在或没固定时返回空串 */
    getTlsPin: function () {
      if (!tlsBridgeAvailable || typeof tlsBridge.getSyncTlsPin !== 'function') return ''
      try {
        return String(tlsBridge.getSyncTlsPin() || '')
      } catch (e) {
        return ''
      }
    },

    /**
     * 读某个地址单独固定过的指纹（阶段 4 的多 pin 槽）。
     *
     * 与 getTlsPin 的分工：getTlsPin 是「默认槽」（老版本唯一的那个键），
     * 这里是「按 host:port 分槽」的那一格。页面侧的回落规则是「先问这里，空了再问默认槽」
     * （见 src/services/sync/tls.ts 的 readSyncTlsPin）。
     *
     * @param {string} url 目标地址（https://host:port/… 或裸 host:port）
     * @returns {string} 规范指纹；桥不在、没固定过或地址不合法时为空串
     */
    getTlsPinFor: function (url) {
      if (!tlsBridgeAvailable || typeof tlsBridge.getSyncTlsPinFor !== 'function') return ''
      try {
        return String(tlsBridge.getSyncTlsPinFor(String(url || '')) || '')
      } catch (e) {
        return ''
      }
    },

    /**
     * 给某个地址单独固定指纹（空串 = 清掉这一格）。
     *
     * @param {string} url 目标地址
     * @param {string} fingerprint 任意写法，冒号/空格会被去掉并转小写
     * @returns {boolean} true = 已交给原生；false = 桥不在、地址解析不出来或格式不对
     */
    setTlsPinFor: function (url, fingerprint) {
      if (!tlsBridgeAvailable || typeof tlsBridge.setSyncTlsPinFor !== 'function') return false
      var text = String(fingerprint === null || fingerprint === undefined ? '' : fingerprint)
      var value = text.replace(/[^0-9a-zA-Z]/g, '').toLowerCase()
      if (value && !/^[0-9a-f]{64}$/.test(value)) return false
      try {
        return tlsBridge.setSyncTlsPinFor(String(url || ''), value) === true
      } catch (e) {
        return false
      }
    },

    /**
     * 固定（空串 = 清除）本机指纹。
     * @param {string} fingerprint 任意写法，冒号/空格会被去掉并转小写
     * @returns {boolean} true = 已交给原生；false = 桥不在或格式不对
     */
    setTlsPin: function (fingerprint) {
      if (!tlsBridgeAvailable) return false
      var text = String(fingerprint === null || fingerprint === undefined ? '' : fingerprint)
      var value = text.replace(/[^0-9a-zA-Z]/g, '').toLowerCase()
      // 非空却不合法：不写，交给页面提示（绝不能把错的当「清除」）
      if (value && !/^[0-9a-f]{64}$/.test(value)) return false
      try {
        tlsBridge.setSyncTlsPin(value)
        return true
      } catch (e) {
        return false
      }
    },
  }

  // ── 扫码配对（手机这一端）─────────────────────────────────────────────────
  //
  // 原生侧（MainActivity.Bridge.startScan → ScanActivity）只做「把像素变成字符串」：
  // 成功了回传 {"ok":true,"raw":"deepseek-sync://…"}，失败回 {"ok":false,"reason":"…"}。
  // 这里只把它变成「一次调用 → 一个 Promise」，语义（解析、校验、过期判断）全在页面侧。
  //
  // 扫码天然是单通道、串行的一次交互（不像同步要同时挂多笔请求），所以只留一个挂起槽：
  // 同时点两次「扫描」时第二次直接返回 scan-busy，不去抢原生的 startActivityForResult
  // （抢了会让第一次的 Promise 永远悬着）。

  var scanBridge = window.__DS_BRIDGE__
  var scanBridgeAvailable = !!(scanBridge && typeof scanBridge.startScan === 'function')
  var scanPending = null
  var scanTimer = 0
  /** 扫码界面开着的最长等待（毫秒）：用户可能在那界面里翻图，给足 3 分钟 */
  var SCAN_TIMEOUT_MS = 180000

  window.__dsScan = {
    available: scanBridgeAvailable,

    /**
     * 调起扫码界面。
     * @returns {Promise<{ok:boolean, raw?:string, reason?:string, detail?:string}>} 永不 reject：
     *          超时也折成 {ok:false, reason:'timeout'}，调用方只看 reason
     */
    start: function () {
      if (!scanBridgeAvailable) {
        return Promise.resolve({ ok: false, reason: 'unavailable' })
      }
      if (scanPending) {
        return Promise.resolve({ ok: false, reason: 'error', detail: 'scan-busy' })
      }
      return new Promise(function (resolve) {
        scanPending = resolve
        scanTimer = window.setTimeout(function () {
          var slot = scanPending
          scanPending = null
          scanTimer = 0
          if (slot) slot({ ok: false, reason: 'timeout' })
        }, SCAN_TIMEOUT_MS)
        try {
          scanBridge.startScan()
        } catch (e) {
          window.clearTimeout(scanTimer)
          scanTimer = 0
          scanPending = null
          resolve({ ok: false, reason: 'error', detail: String(e) })
        }
      })
    },

    /**
     * 原生回传入口，由 MainActivity.onActivityResult 用 evaluateJavascript 调用。
     * @param {string|Object} payload JSON 字符串（或已解析的对象）
     * @returns {boolean} true = 这次结果被某次 start() 收下了；false = 没有等待中的调用（丢弃）
     */
    onResult: function (payload) {
      var slot = scanPending
      scanPending = null
      if (scanTimer) {
        window.clearTimeout(scanTimer)
        scanTimer = 0
      }
      if (!slot) return false
      var value = payload
      if (typeof payload === 'string') {
        try {
          value = JSON.parse(payload)
        } catch (e) {
          value = null
        }
      }
      slot(value && typeof value === 'object' ? value : { ok: false, reason: 'error' })
      return true
    },
  }

  // ── 手机当数据主机（阶段 3）───────────────────────────────────────────────
  //
  // 原生侧（MainActivity.Bridge → HostRuntime / HostService → host/HostServer）提供：
  //   startHost()                   打开（前台 Service 接管生命周期），返回状态 JSON
  //   stopHost()                    关闭（端口释放、通知消失），返回状态 JSON
  //   getHostStatus()               只读状态，返回状态 JSON
  //   setHostPort(port)             改端口（运行中会重启监听），返回状态 JSON
  //   setHostMasterToken(token)     设/清主口令，返回状态 JSON
  //   hostGroup()                   组信息，返回 {ok, group} 或 {ok:false, code, error}
  //   hostCreateGroup(id, name, gn) 建组，响应与 POST /api/group/create 同形
  //   hostInvite()                  生成配对码，响应与 POST /api/group/invite 同形
  //   hostRevoke(deviceId)          移除成员，响应与 POST /api/group/revoke 同形
  //   hostImportRecords(json)       把本机页面记录推进主机（阶段 4），响应与 POST /api/host/import 同形
  //   hostExportState()             把主机全量导给页面（阶段 4），响应与 GET /api/host/export 同形
  // 状态字段（running / port / certFingerprint / groupId / error …）见
  // HostServer.Status#toJson —— 那是唯一的定义处，不要在这里另写一份字段说明。
  //
  // 本对象只做四件事：能力探测（浏览器里没有桥）、JSON 解析容错、异常吞掉、参数透传。
  // 页面拿到的永远是「对象或 null」，不用关心桥回的是字符串。
  // 组操作的响应体与电脑版 HTTP 端点同形，所以设置页可以直接复用 PairQr 那张二维码。

  var hostBridge = window.__DS_BRIDGE__
  var hostBridgeAvailable = !!(hostBridge && typeof hostBridge.startHost === 'function')

  /**
   * 桥回的 JSON（状态或组操作响应）→ 对象。
   * @param {string|Object} raw 原生返回的 JSON 字符串（或已经解析好的对象）
   * @returns {Object|null} 解析不出来时给 null，调用方按「读不到状态」处理
   */
  var parseHostStatus = function (raw) {
    if (raw && typeof raw === 'object') return raw
    if (typeof raw !== 'string' || raw === '') return null
    try {
      var parsed = JSON.parse(raw)
      return parsed && typeof parsed === 'object' ? parsed : null
    } catch (e) {
      return null
    }
  }

  /**
   * 调一个「回 JSON 的桥方法」，并把结果解析成对象。
   *
   * 三个阶段都靠它：能力探测（浏览器里没有桥 → null）、参数透传（apply，省掉
   * 每个方法的样板）、异常吞掉（桥方法抛异常在页面上是个没有上下文的 EvalError）。
   *
   * @param {string} name 桥方法名（__DS_BRIDGE__ 上的方法）
   * @param {Array} [args] 传给桥方法的参数
   * @returns {Object|null} 解析后的对象；桥不在、方法不在或解析失败都是 null
   */
  var callHostJson = function (name, args) {
    if (!hostBridgeAvailable || typeof hostBridge[name] !== 'function') return null
    try {
      return parseHostStatus(hostBridge[name].apply(hostBridge, args || []))
    } catch (e) {
      return null
    }
  }

  window.__dsHost = {
    available: hostBridgeAvailable,

    /**
     * 打开数据主机。
     * 注意：首次启动要在原生侧生成 RSA 2048 私钥（手机上 0.3–1 s），这一次调用会等它。
     * @returns {Object|null} 启动后的状态；桥不在或失败时为 null（失败原因在 status.error）
     */
    start: function () {
      if (!hostBridgeAvailable) return null
      try {
        return parseHostStatus(hostBridge.startHost())
      } catch (e) {
        return null
      }
    },

    /**
     * 关闭数据主机（端口随之释放）。
     * @returns {Object|null} 关闭后的状态；桥不在时为 null
     */
    stop: function () {
      if (!hostBridgeAvailable) return null
      try {
        return parseHostStatus(hostBridge.stopHost())
      } catch (e) {
        return null
      }
    },

    /**
     * 只读当前状态（不启不停），适合做轮询。
     * @returns {Object|null} 状态；桥不在时为 null
     */
    status: function () {
      if (!hostBridgeAvailable || typeof hostBridge.getHostStatus !== 'function') return null
      try {
        return parseHostStatus(hostBridge.getHostStatus())
      } catch (e) {
        return null
      }
    },

    /**
     * 改监听端口。运行中会顺带重启监听（SSLServerSocket 的端口构造时就定了）。
     * @param {number} port 1024–65535
     * @returns {Object|null} 状态；端口非法时 status.error 里带原因
     */
    setPort: function (port) {
      return callHostJson('setHostPort', [port])
    },

    /**
     * 设置主口令（空串 = 清除）。太短（<8 位）会原生拒掉，原因在 status.error。
     * @param {string} token 口令明文
     * @returns {Object|null} 状态；tokenRequired 反映新值
     */
    setMasterToken: function (token) {
      return callHostJson('setHostMasterToken', [token])
    },

    /**
     * 组信息（对外视图，与电脑版 GET /api/group 的 group 同形）。
     * @returns {Object|null} {ok:true, group:{…}|null} 或 {ok:false, code, error}
     */
    group: function () {
      return callHostJson('hostGroup')
    },

    /**
     * 建组：本机作为第一台设备（canHost 固定 true）。
     * @param {string} deviceId 本机设备 id（用设置里那份，保证与客户端身份一致）
     * @param {string} deviceName 设备显示名
     * @param {string} groupName 组名（可空）
     * @returns {Object|null} {ok, group, deviceToken, invite, certFingerprint, pair} 或 {ok:false, code, error}
     */
    createGroup: function (deviceId, deviceName, groupName) {
      return callHostJson('hostCreateGroup', [deviceId, deviceName, groupName])
    },

    /**
     * 生成一次性配对码（10 分钟有效，一次性使用）。
     * @returns {Object|null} {ok, invite:{code,expiresAt}, certFingerprint, pair} 或 {ok:false, code, error}
     */
    invite: function () {
      return callHostJson('hostInvite')
    },

    /**
     * 移除组里的设备（主机自己不能移除）。
     * @param {string} deviceId 目标设备 id
     * @returns {Object|null} {ok, group} 或 {ok:false, code, error}
     */
    revoke: function (deviceId) {
      return callHostJson('hostRevoke', [deviceId])
    },

    /**
     * 把本机页面的记录推进主机（阶段 4 方案 B：原生直接读写 SyncStore，幂等）。
     *
     * 参数是 JSON 字符串（跨 JNI 只传基本类型）：
     *   {"records":[…],"includeState":true}
     * 分批导入时除最后一批外传 includeState:false —— 能把「合并后的全量」省掉。
     *
     * @param {string} payload JSON 文本
     * @returns {Object|null} {ok, accepted, rejected, collapsed, total, records?} 或 {ok:false, code, error}
     */
    importRecords: function (payload) {
      return callHostJson('hostImportRecords', [String(payload === undefined ? '' : payload)])
    },

    /**
     * 把主机里的全量记录（含墓碑）导给页面。
     * @returns {Object|null} {ok, format, version, time, records, total} 或 {ok:false, code, error}
     */
    exportState: function () {
      return callHostJson('hostExportState')
    },
  }

  // ── 返回键 ────────────────────────────────────────────────────────────────

  /** 最上层弹窗：Modal 渲染成 [role="dialog"]，叠放时后打开的排在文档后面 */
  var topDialog = function () {
    var list = document.querySelectorAll('[role="dialog"]')
    return list.length ? list[list.length - 1] : null
  }

  /**
   * 派发一次 Esc。事件目标是当前焦点元素（真实按键就是这样），而不是 document 本身：
   * 派在 document 上走的是「目标阶段」，document 上的监听器不分捕获/冒泡都会执行，
   * Select 那套 captureEscape + stopPropagation「只关自己浮层、不连带关弹窗」就失效了。
   *
   * @returns {boolean} 事件是否真的派发成功（拿到 KeyboardEvent 构造器才能构造）
   */
  var pressEscape = function () {
    var target = document.activeElement || document.body
    var event
    try {
      event = new KeyboardEvent('keydown', {
        key: 'Escape',
        code: 'Escape',
        keyCode: 27,
        which: 27,
        bubbles: true,
        cancelable: true,
      })
    } catch (e) {
      return false
    }
    target.dispatchEvent(event)
    return true
  }

  /** 点弹窗遮罩关闭它：Modal 的遮罩用 onMouseDown，且要求 event.target === currentTarget */
  var clickOverlay = function (dialog) {
    var overlay = dialog.parentElement
    if (!overlay) return
    try {
      overlay.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }))
    } catch (e) {
      // 兜底失败也无妨：这次按键仍算已消费，弹窗开着时用户还可以点 × 关闭
    }
  }

  /**
   * 页面侧的返回键入口，由 MainActivity.onBackPressed 用 evaluateJavascript 调用。
   *
   * @returns {boolean} true = 这次返回键已被页面消费；false = 页面没有可回退的层级
   */
  window.__dsBack = function () {
    // 层 1：下拉浮层（Select 的 listbox、Menu 菜单）盖在弹窗之上，先关它
    if (document.querySelector('[role="listbox"],[role="menu"]')) return pressEscape()

    // 层 2：弹窗（设置、导入覆盖确认、删除确认…）。Esc 交给 Modal 自己处理，只关最上层。
    var dialog = topDialog()
    if (dialog) {
      if (!pressEscape()) return false
      // Esc 发出去却没关掉（旧 WebView 上就踩过：Modal 的处理函数抛了 TypeError）时兜底：
      // 放到 setTimeout 里再看一眼，还挂着就点遮罩。必须异步 —— React 的状态更新是异步
      // 刷新的，同一轮里 isConnected 必然还是 true，此时补点遮罩会把两层界面一起关掉。
      window.setTimeout(function () {
        if (dialog.isConnected) clickOverlay(dialog)
      }, 0)
      return true
    }

    // 层 3：移动端抽屉（会话列表）开着 → 点遮罩收起，与用户点空白处同一个入口
    var mask = document.querySelector('[class*="drawerMask-"]')
    if (mask) {
      mask.click()
      return true
    }

    // 层 4：移动端会话详情页 → 回会话列表（打开抽屉）。
    // 判据是顶栏同时有「打开边栏」和「开启新对话」两个按钮：只有会话详情页会渲染后者；
    // 新对话页没有上一层，落到最后 return false，由原生退出应用。
    var menu = document.querySelector(
      'button[aria-label="打开边栏"],button[aria-label="Open sidebar"]'
    )
    var fresh = document.querySelector(
      'button[aria-label="开启新对话"],button[aria-label="New chat"]'
    )
    if (menu && fresh) {
      menu.click()
      return true
    }

    return false
  }

  /** 把 blob 读成 base64（跨 JNI 只能传基本类型，字符串是最省事的一种） */
  var toBase64 = function (blob, onDone, onFail) {
    var reader = new FileReader()
    reader.onload = function () {
      var data = String(reader.result)
      var comma = data.indexOf(',')
      onDone(comma < 0 ? '' : data.slice(comma + 1), blob.type)
    }
    reader.onerror = function () {
      onFail('读取导出内容失败')
    }
    reader.readAsDataURL(blob)
  }

  document.addEventListener(
    'click',
    function (event) {
      var target = event.target
      var anchor = target && target.closest ? target.closest('a[download]') : null
      if (!anchor || !anchor.href || anchor.href.indexOf('blob:') !== 0) return
      event.preventDefault()
      event.stopPropagation()

      var name = anchor.download || 'export.bin'
      fetch(anchor.href)
        .then(function (response) {
          return response.blob()
        })
        .then(function (blob) {
          toBase64(
            blob,
            function (base64, mime) {
              window.__DS_BRIDGE__.saveBase64(name, mime || 'application/octet-stream', base64)
            },
            function (message) {
              window.__DS_BRIDGE__.toast(message)
            }
          )
        })
        .catch(function () {
          window.__DS_BRIDGE__.toast('导出失败：读不到文件内容')
        })
    },
    true
  )
})()
