package ds.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.ConsoleMessage;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebChromeClient.FileChooserParams;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONObject;

import ds.app.host.HostRuntime;
import ds.app.host.HostServer;
import ds.app.host.SelfSignedCert;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.Map;

/**
 * WebView 壳：把构建产物 dist/ 打进 APK 的 assets，用自定义 https 源供给给页面。
 *
 * 为什么不用 file:// 加载 assets
 * ==============================
 * file:// 是不透明源（opaque origin），localStorage 在部分 WebView 上被限制、
 * IndexedDB 直接不可用 —— 而本应用的会话与附件原件全在 IndexedDB 里。
 * https://dsapp.local/ 是真正的安全源，存储 API 全部可用；请求在
 * shouldInterceptRequest 里被就地换成本地 assets，一个字节都不出网。
 *
 * 为什么前端不需要为 APK 改一行
 * ============================
 * rspack 的 publicPath 是 'auto'，运行时按当前脚本地址推导资源根，因此同一份
 * dist/ 在 http(s)://、file://、https://dsapp.local/ 下都能跑：入口
 * /index.html 引的相对路径 static/js/main.<hash>.js 落到 assets/static/js/…
 *
 * shell.js 怎么进页面（注入时机）
 * ==============================
 * 必须在主脚本之前。主脚本是 defer，按规范排在所有经典脚本之后执行；而首帧渲染就可能
 * 调用 polyfill 里的方法（实测：侧栏时间线分组调 r.at(-1)，缺 at 直接整页白屏，
 * 见 .dsh/.project/20261115-旧WebView兼容修复/08c-at-race-list.json：rootLen 21794 → 0）。
 * 所以 serveAsset 供 index.html 时把 <script src="/shell.js"></script> 插到 <head> 最前面：
 * 经典同步脚本，解析到就执行，一定先于 defer 的主包。
 * onPageFinished 那次注入保留为兜底（shell.js 自带 window.__dsShell 幂等闸门，
 * 重复执行只是空转），用于兜住 /shell.js 请求失败或页面不经本类供给的极端情况。
 *
 * 与 WebView 能力缺口对应的三处补丁
 * =================================
 *   1. 返回键 —— 单页应用没有 history，原生只能问页面；页面侧由 assets/shell.js
 *      提供 window.__dsBack()（按「浮层 → 弹窗 → 抽屉 → 会话页」由内往外回退），
 *      返回 false 时原生才决定 goBack 或退出，见 onBackPressed 与该文件注释。
 *   2. blob: 导出 —— WebView 没有下载管理器，<a download> 点了没反应；
 *      shell.js 拦截后把内容转成 base64 交给本类的 Bridge.saveBase64，
 *      再用系统文件选择器落盘。
 *   3. <input type=file> —— 不覆写 onShowFileChooser，选文件请求会被静默丢弃。
 *
 * 注意：本类不能用 lambda / 方法引用。javac 以 android.jar 作 bootclasspath 编译，
 * 里面没有 java.lang.invoke.LambdaMetafactory，lambda 会直接编译失败。
 */
@SuppressWarnings("deprecation") // onBackPressed / SYSTEM_UI_FLAG_LIGHT_STATUS_BAR 在 API 30+ 标注过时，但在 minSdk 26 上行为最稳，见各自注释
public class MainActivity extends Activity {

    /** 前端资源的虚拟来源。域名带 https 只是为了让 WebView 认定为安全源。 */
    private static final String ORIGIN = "https://dsapp.local";
    private static final String START_URL = ORIGIN + "/index.html";

    /** 壳层补丁脚本的 assets 路径。由构建脚本从 android/shell/ 拷进 APK。 */
    private static final String SHELL_ASSET = "shell.js";

    /** 入口 HTML 在 assets 内的相对路径。只有它需要插入壳层脚本标签。 */
    private static final String ENTRY_HTML = "index.html";

    /**
     * 插到入口 HTML &lt;head&gt; 最前面的脚本标签。
     *
     * 不能带 defer / async：主脚本是 defer，而 defer 脚本排在所有经典脚本之后执行，
     * 所以「经典同步」这一段必然先于主包跑完 —— 这正是修首帧白屏的关键。
     * data-ds-shell 只是「这份 HTML 已经插过」的识别标记，用于保证注入幂等。
     */
    private static final String SHELL_TAG = "<script src=\"/shell.js\" data-ds-shell></script>";

    /** 上面那个标签的识别标记。 */
    private static final String SHELL_MARK = "data-ds-shell";

    /** 设为 true 可用 chrome://inspect 调试线上 WebView。仅调试时打开。 */
    private static final boolean DEBUG_DEFAULT = false;

    /** ACTION_CREATE_DOCUMENT 的请求码（导出落盘）。 */
    private static final int REQ_SAVE_DOCUMENT = 1002;

    /** 网页里 <input type=file> 选文件的请求码。回调形态与导出完全不同，必须分开。 */
    private static final int REQ_PICK_FILE = 1003;

    /** 页面点「扫描二维码」调起 ScanActivity 的请求码。结果用 evaluateJavascript 回传。 */
    private static final int REQ_SCAN_QR = 1004;

    /** 单次导出的体积上限：base64 跨 JNI 传字符串，太大容易在低端机上 OOM。 */
    private static final int MAX_SAVE_BYTES = 48 * 1024 * 1024;

    // ── 手机当数据主机（阶段 1 骨架 + 阶段 2 协议 + 阶段 3 前台服务）───────────
    // 现状：自签 HTTPS 服务实现 /api/{health,state,sync} 与 /api/group/*，与电脑版
    // sync-server 逐字段一致（对拍见 tools/host-sync-check.ps1）。阶段 3 起监听器由前台
    // Service（ds.app.HostService）持有，因此语义变成「开关开着就一直跑」：退到后台、锁屏、
    // 任务被划掉都继续，进程被系统杀掉后由 START_STICKY 重建并恢复监听。
    // 本类只负责三件事：JS 桥 / adb 入口的开关、状态查询、以及把状态同步给 Service 的通知。
    //
    // 所有本机配置（端口、指纹、主口令、想不想开着、本机设备 id/令牌）都在 HostPrefs 里，
    // 键名与阶段 1/2 一致，升级后沿用旧值。

    /** 主机默认端口。与桌面 sync-server 的 7788 错开，免得同网段两套服务互相占位。 */
    private static final int DEFAULT_HOST_PORT = HostServer.DEFAULT_PORT;

    /** SharedPreferences 文件名（与 HostPrefs 同一份；这里只给同步证书指纹等既有的键用）。 */
    private static final String PREFS = HostPrefs.PREFS;

    /** 请求 POST_NOTIFICATIONS 的请求码（Android 13+ 才需要，拒绝也不影响主机功能）。 */
    private static final int REQ_POST_NOTIFICATIONS = 1005;

    private boolean debugMode = DEBUG_DEFAULT;

    private WebView web;

    /**
     * 同步服务证书的默认指纹（SHA-256 小写十六进制、无冒号），也就是**旧版唯一的那个槽**。
     *
     * 由配对流程/设置页通过 __DS_BRIDGE__.setSyncTlsPin 写入；空串表示没有固定。
     * 阶段 4 起它是「按目标地址的映射」的兜底（见 {@link #syncTlsPins}）：
     * 查不到对应 host:port 时仍用这一份，于是老版本落盘的单个 pin 升级后照样能用。
     */
    private String syncTlsPin = "";

    /**
     * 按目标地址分开的证书指纹：{@code "host:port" → 指纹}（阶段 4）。
     *
     * 为什么必须分开：一台手机可能同时是「给别人连的主机」和「连电脑 7788 的客户端」，
     * 还可能是「加入了另一台手机的主机」——几个目标的证书各不相同。只有一个槽时，
     * 谁后固定谁赢，另一条链路就会在 TLS 层被 cancel（表现为「昨天能同步，今天连不上」）。
     *
     * 键的规范与页面侧一致（src/services/sync/tls.ts 的 pinKeyFromServer）：主机名小写、
     * 去掉 IPv6 的方括号、省略端口按 443 补。落盘在 SharedPreferences 的
     * "sync_tls_pins"（一个 JSON 对象），进程重启后仍然有效。
     */
    private final Map<String, String> syncTlsPins = new HashMap<String, String>();

    /** 多 pin 映射的落盘键（与旧的单槽 "sync_tls_pin" 并存，见 syncTlsPins）。 */
    private static final String PREFS_PINS = "sync_tls_pins";

    /**
     * 主机端口：onCreate 从 HostPrefs 读回，可被 intent extra hostPort 覆盖。
     *
     * 实例本身不在这里 —— 它归 HostRuntime 所有（Activity 销毁不该带走监听），见 hostStart()。
     */
    private int hostPort = DEFAULT_HOST_PORT;

    /**
     * 前台可见的主机开关按钮。
     *
     * 只有 intent extra hostPanel=true 时才创建。阶段 3 起正式入口是设置页的「手机主机」面板
     * （`src/components/settings/HostSettings.tsx`），这枚按钮=验收脚本与调试用的旁路，
     * 不加 extra 就完全不存在，普通用户看不到。
     */
    private Button hostPanelButton;

    /**
     * 取 SslError 里那张证书的 DER 编码。
     *
     * 为什么要写这么绕：`SslCertificate.getX509Certificate()` 是 **API 29** 才加的，
     * 而本应用 minSdk 26。在 Android 9（API 28，本机雷电实测）上直接调用会抛
     * `NoSuchMethodError: No virtual method getX509Certificate()` —— 注意它不是 Exception，
     * catch (Exception) 根本接不住，进程当场崩（实测：点「配对并加入」→ App 直接消失）。
     *
     * 所以：
     *   - API 29+：走 getX509Certificate()，拿不到就落到下面的通用路径；
     *   - API 26–28：只能走 SslCertificate.saveState()，Bundle 里的 "x509" 就是 DER 字节
     *     （这个键从 API 1 起就在，AOSP 里是 SslCertificate.X509_CERTIFICATE = "x509"）。
     * 两条路最后都交给 CertificateFactory 解析成 X509Certificate，指纹算法完全一致。
     *
     * @param certificate WebView 交来的证书（SslCertificate）
     * @return DER 字节；两条路都拿不到时返回 null（调用方按「不匹配」处理，绝不 proceed）
     */
    private byte[] certificateBytes(android.net.http.SslCertificate certificate) {
        if (certificate == null) {
            return null;
        }
        // ① API 29+ 的公开方法
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                X509Certificate x509 = certificate.getX509Certificate();
                if (x509 != null) {
                    return x509.getEncoded();
                }
            } catch (Exception e) {
                bridgeLog("getX509Certificate 失败：" + e);
            }
        }
        // ② 反射私有字段：API 26–28 上这是唯一能拿到原始 DER 的稳定办法
        //    （mCertificate 是 byte[]；mX509Certificate 是 API 29+ 的字段，两个都试）
        Object field = readPrivateField(certificate, "mX509Certificate");
        if (field instanceof X509Certificate) {
            try {
                return ((X509Certificate) field).getEncoded();
            } catch (Exception e) {
                bridgeLog("mX509Certificate.getEncoded 失败：" + e);
            }
        }
        field = readPrivateField(certificate, "mCertificate");
        if (field instanceof byte[]) {
            return (byte[]) field;
        }
        // ③ saveState 的 Bundle（跨版本约定是 "x509" 键放 DER）
        try {
            android.os.Bundle state = android.net.http.SslCertificate.saveState(certificate);
            if (state != null) {
                bridgeLog("saveState 键：" + state.keySet());
                byte[] der = state.getByteArray("x509");
                if (der != null) {
                    return der;
                }
            }
        } catch (Exception e) {
            bridgeLog("saveState 失败：" + e);
        }
        return null;
    }

    /**
     * 读一个私有字段（拿不到就返回 null，不抛异常）。
     *
     * 为什么要碰私有字段：Android 9 及以下没有公开 API 能从 SslCertificate 里取出证书 DER，
     * 而这串指纹是「自签证书固定」唯一的判据。只读、只在这条错误回调里调用一次，失败就按
     * 「不匹配」处理（绝不 proceed）—— 所以拿不到不构成安全问题，只是那条路连不上。
     *
     * @param target 目标对象
     * @param name   字段名
     * @return 字段值；字段不存在/被隐藏 API 策略挡住/无权访问时返回 null
     */
    private Object readPrivateField(Object target, String name) {
        try {
            java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ── 按目标地址分别固定证书指纹（阶段 4）────────────────────────────────
    //
    // 规则（与页面侧 src/services/sync/tls.ts 的 pinKeyFromServer 逐条一致）：
    //   键 = 主机名小写 + ":" + 端口（省略端口按 443）；IPv6 去掉方括号。
    //   取值 = 该键那一格；没有这一格 → 回落到旧的单槽 syncTlsPin；两者都没有 → 拒绝。
    //
    // 为什么回落到单槽：老版本只存了一个键 "sync_tls_pin"，升级后不能要求用户重新配对，
    // 于是把它当成「默认指纹」—— 只要那个地址没单独固定过，就仍用这一份。

    /**
     * 把 URL 收敛成 pin 映射的键。
     *
     * @param url 形如 https://192.168.1.7:8788/api/state（也可以是裸 host:port）
     * @return {@code "host:port"}；解析不出主机名时空串
     */
    private static String pinKey(String url) {
        if (url == null) return "";
        String text = url.trim().toLowerCase(java.util.Locale.ROOT);
        int scheme = text.indexOf("://");
        if (scheme >= 0) text = text.substring(scheme + 3);
        int end = text.length();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        text = text.substring(0, end);
        // 剥掉 userinfo：挡住 http://127.0.0.1:80@evil.example 这类混淆写法
        int at = text.lastIndexOf('@');
        if (at >= 0) text = text.substring(at + 1);
        String host;
        String port = "443";
        if (text.startsWith("[")) {
            int close = text.indexOf(']');
            if (close <= 0) return "";
            host = text.substring(1, close);
            String rest = text.substring(close + 1);
            if (rest.startsWith(":") && rest.length() > 1) port = rest.substring(1);
        } else {
            int colon = text.lastIndexOf(':');
            if (colon >= 0) {
                host = text.substring(0, colon);
                port = text.substring(colon + 1);
            } else {
                host = text;
            }
        }
        if (host.isEmpty() || port.isEmpty()) return "";
        return host + ":" + port;
    }

    /**
     * 这个地址该用哪个指纹：先看 per-host 表，再回落到旧的单槽。
     *
     * @param url 目标地址（WebView 给的 SslError#getUrl）
     * @return 规范指纹；两边都没有时空串（调用方按「不匹配」处理）
     */
    private String pinForUrl(String url) {
        String key = pinKey(url);
        if (!key.isEmpty()) {
            String pinned = syncTlsPins.get(key);
            if (pinned != null && !pinned.isEmpty()) return pinned;
        }
        return syncTlsPin == null ? "" : syncTlsPin;
    }

    /**
     * 把任意写法收敛成规范指纹。
     *
     * @param fingerprint 可能带冒号/空格/大写
     * @return 64 位小写十六进制；不合法时空串
     */
    private static String normalizeFingerprint(String fingerprint) {
        String normalized = fingerprint == null
                ? ""
                : fingerprint.replace(":", "").replace(" ", "").trim().toLowerCase(java.util.Locale.ROOT);
        return normalized.matches("[0-9a-f]{64}") ? normalized : "";
    }

    /** 日志里只打前 16 位：完整指纹又长又没用（要全的看设置页那一栏） */
    private static String shortFingerprint(String fingerprint) {
        if (fingerprint == null || fingerprint.isEmpty()) return "(空)";
        return fingerprint.length() > 16 ? fingerprint.substring(0, 16) + "…" : fingerprint;
    }

    /**
     * 从 SharedPreferences 读回 per-host 的 pin 表（坏值一律丢掉，不影响启动）。
     *
     * @sideeffect 覆盖 {@link #syncTlsPins}
     */
    private void readSyncTlsPins() {
        syncTlsPins.clear();
        String raw = getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREFS_PINS, "");
        if (raw == null || raw.trim().isEmpty()) return;
        try {
            JSONObject stored = new JSONObject(raw);
            java.util.Iterator<String> keys = stored.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String value = normalizeFingerprint(stored.optString(key, ""));
                if (!key.isEmpty() && !value.isEmpty()) syncTlsPins.put(key, value);
            }
        } catch (Exception broken) {
            bridgeLog("per-host 证书指纹读不出来，按空表处理：" + broken);
        }
    }

    /**
     * 把 per-host 的 pin 表写回 SharedPreferences。
     *
     * @sideeffect 写磁盘（apply）
     */
    private void persistSyncTlsPins() {
        JSONObject stored = new JSONObject();
        try {
            for (Map.Entry<String, String> entry : syncTlsPins.entrySet()) {
                stored.put(entry.getKey(), entry.getValue());
            }
        } catch (Exception failure) {
            // JSONObject.put 只声明 JSONException，键值都是非 null 字符串，实际到不了这里
            bridgeLog("per-host 证书指纹序列化失败：" + failure);
            return;
        }
        getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putString(PREFS_PINS, stored.toString())
                .apply();
    }

    /** 待落盘的内容（用户还在系统文件选择器里挑位置时暂存）。 */
    private volatile byte[] pendingBytes = null;
    private volatile String pendingName = "";
    private volatile String pendingMime = "application/octet-stream";

    /**
     * 文件选择的回填通道（用户还在系统选择器里挑文件时暂存）。
     *
     * 必须存成成员字段：onShowFileChooser 与 onActivityResult 是两个独立回调，
     * 中间隔着用户操作，没有别的办法把 ValueCallback 传过去。
     * WebView 的约定是「每次 onShowFileChooser 必须恰好回调一次」：漏回调或回调两次，
     * 都会让这个 input 在本页生命周期内彻底失效（第二次点击再无反应）。
     */
    private volatile ValueCallback<Uri[]> filePathCallback = null;
    private volatile boolean pendingFilePathMultiple = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);

        // 调试开关用 intent extra 传，不改代码即可切换：
        //   adb shell am start -n ds.app/.MainActivity --ez debug true
        // 打开后 WebView 可用 chrome://inspect 调试，JS 控制台也会转到 logcat（tag: DSApp）
        debugMode = getIntent() != null && getIntent().getBooleanExtra("debug", DEBUG_DEFAULT);
        syncTlsPin = getSharedPreferences(PREFS, MODE_PRIVATE).getString("sync_tls_pin", "");
        readSyncTlsPins();

        // 手机当数据主机：端口读上次的值，开关由 intent extra 驱动（验收脚本与调试用；
        // 正式入口是设置页「手机主机」）。两条命令：
        //   adb shell am start -n ds.app/.MainActivity --ez host true --ez hostPanel true
        //   adb shell am start -n ds.app/.MainActivity --ez host true --ez hostPort 8789
        hostPort = HostPrefs.port(this);
        Intent launch = getIntent();
        int portArg = launch != null ? launch.getIntExtra("hostPort", 0) : 0;
        if (portArg >= 1024 && portArg <= 65535) hostPort = portArg;
        boolean hostOnLaunch = launch != null && launch.getBooleanExtra("host", false);
        boolean showHostPanel = launch != null && launch.getBooleanExtra("hostPanel", false);

        web = new WebView(this);
        if (showHostPanel) {
            setContentView(wrapWithHostPanel(web), new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            setContentView(web, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        // IndexedDB / localStorage 依赖 DOM storage；本应用的会话就在 IndexedDB 里
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        // file:// 一律关掉以收紧攻击面；content:// 必须放开 ——
        // 系统选择器回传的是 content:// Uri，WebView 要经 ContentResolver 去读它，
        // setAllowContentAccess(false) 时读不到，<input type=file> 会表现为"选了没反应"。
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        // 不跟随系统字体缩放，避免大字号下布局崩掉（页面自己有字号设置）
        s.setTextZoom(100);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // 不设 useWideViewPort / loadWithOverviewMode：保持默认（关闭），
        // 布局宽度 = WebView 宽度（设备 CSS 宽度），页面里的
        // matchMedia('(min-width: 768px)') 因此能正确判出手机形态。

        if (debugMode) WebView.setWebContentsDebuggingEnabled(true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                return serveAsset(req.getUrl());
            }

            /**
             * 自签证书固定：只有指纹与配对时记录的一致才放行。
             *
             * 不能用「用户点继续」的通用 SSL 错误弹窗：那等于放弃校验。
             * 指纹在配对时由页面通过 __DS_BRIDGE__.setSyncTlsPinFor(地址, 指纹) 写入，
             * 没有指纹时直接取消（不允许 TOFU）。
             *
             * 阶段 4 起按目标地址取指纹（{@link #pinForUrl}）：先查 host:port 那一格，
             * 查不到才回落到旧的单槽 —— 于是「同时当主机 + 连电脑」两条链路各用各的 pin。
             */
            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                String pinned = pinForUrl(error.getUrl());
                if (!pinned.isEmpty()) {
                    try {
                        byte[] encoded = certificateBytes(error.getCertificate());
                        if (encoded != null) {
                            byte[] digest = MessageDigest.getInstance("SHA-256").digest(encoded);
                            StringBuilder hex = new StringBuilder(digest.length * 2);
                            for (byte b : digest) {
                                hex.append(String.format("%02x", b));
                            }
                            if (pinned.equals(hex.toString())) {
                                handler.proceed();
                                return;
                            }
                            bridgeLog("证书指纹不匹配（" + pinKey(error.getUrl()) + "）：期望 "
                                    + shortFingerprint(pinned) + "，实际 " + shortFingerprint(hex.toString()));
                        } else {
                            bridgeLog("取不到证书内容，按不匹配处理");
                        }
                    } catch (Exception e) {
                        bridgeLog("校验同步证书失败：" + e);
                    }
                } else {
                    bridgeLog("没有为该地址固定过证书指纹：" + pinKey(error.getUrl()) + "（不允许 TOFU，已取消）");
                }
                handler.cancel();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (u != null && "dsapp.local".equals(u.getHost())) return false;
                openExternally(u);
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // 兜底注入：正常路径下 index.html 里的 <script src="/shell.js"> 早已执行过，
                // 这里再跑一次是空转（shell.js 顶部有 window.__dsShell 幂等闸门）。
                // 保留它只为兜住「/shell.js 没加载成功」或「页面不经 serveAsset 供给」的情况，
                // 那时返回键会退化为直接退出，不至于完全没补丁。失败也不影响主流程。
                injectShell();
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            // markdown 里的外链是 target=_blank，走这里转到系统浏览器
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture,
                                          android.os.Message resultMsg) {
                WebView tmp = new WebView(MainActivity.this);
                tmp.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                        openExternally(r.getUrl());
                        return true;
                    }
                });
                ((WebView.WebViewTransport) resultMsg.obj).setWebView(tmp);
                resultMsg.sendToTarget();
                return true;
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                if (debugMode) {
                    android.util.Log.d("DSApp", m.message() + "  (line " + m.lineNumber() + ")");
                }
                return debugMode;
            }

            /**
             * 网页里点了 <input type=file>（本项目即「导入对话记录」）。
             *
             * 不覆写这个方法，WebView 就静默丢掉这次选择请求 —— 表现正是"点了没反应"。
             * 返回 true 表示"请求已接管"，随后必须且只能调用一次 filePathCallback：
             *   选中 → onReceiveValue(new Uri[]{...})；取消 → onReceiveValue(null)。
             * 取消那次尤其不能漏，否则该 input 在本页内第二次点击永久失效。
             */
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                // 上一次请求还没回就又被点了一次：先把旧的以 null 结掉，再换新的
                cancelPendingFileChooser();

                filePathCallback = callback;
                pendingFilePathMultiple = params != null
                        && params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;

                String[] accept = params == null ? null : params.getAcceptTypes();
                final String mime = pickerMime(accept);
                bridgeLog("onShowFileChooser accept=" + joinAccept(accept)
                        + " → type=" + mime + " multiple=" + pendingFilePathMultiple);

                // ACTION_GET_CONTENT：不需要任何权限，也不需要 FileProvider。
                // 返回的 Uri 是 content:// 且由系统自带读授权，这里再把 flag 显式写上，
                // 免得个别 ROM 没给、WebView 拿去读时又打不开。
                final Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                i.setType(mime);
                if (pendingFilePathMultiple) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                // 单选时给每个具体类型：部分 ROM 的文件选择器认 EXTRA_MIME_TYPES 比认 setType 准
                if (!"*/*".equals(mime) && !"image/*".equals(mime) && accept != null) {
                    i.putExtra(Intent.EXTRA_MIME_TYPES, accept);
                }

                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        try {
                            startActivityForResult(i, REQ_PICK_FILE);
                        } catch (Exception e) {
                            // 起不来也要结掉回调，否则 input 就废了
                            cancelPendingFileChooser();
                            toastUi("无法打开文件选择器：" + e.getMessage());
                        }
                    }
                });
                return true;
            }
        });

        // 注入名必须与 android/shell/shell.js 里调用的 window.__DS_BRIDGE__ 一致
        web.addJavascriptInterface(new Bridge(), "__DS_BRIDGE__");

        // http(s) 下载交给系统浏览器：WebView 自己没有下载管理器，
        // 不接管的话点了没反应。blob: / data: 由 shell.js 走 Bridge 落盘，到不了这里。
        web.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                bridgeLog("onDownloadStart " + url + " (" + contentLength + " bytes)");
                openExternally(Uri.parse(url));
            }
        });

        applyBarColors(isNight());
        web.loadUrl(START_URL);

        // 主机必须等 setContentView 之后再起（开关按钮要更新文案）；
        // 密钥生成 + 绑端口不能占 UI 线程（首次 0.3–1 s），所以丢给 worker。
        if (showHostPanel) updateHostPanel();
        if (hostOnLaunch) {
            new Thread(new Runnable() {
                @Override public void run() {
                    startHostFromUi();
                }
            }, "ds-host-boot").start();
        }
    }

    // ── assets 供给 ─────────────────────────────────────────────────────────

    private static final Map<String, String> MIME = new HashMap<>();
    static {
        MIME.put("html", "text/html");
        MIME.put("js", "application/javascript");
        MIME.put("mjs", "application/javascript");
        MIME.put("css", "text/css");
        MIME.put("json", "application/json");
        MIME.put("webmanifest", "application/manifest+json");
        MIME.put("png", "image/png");
        MIME.put("jpg", "image/jpeg");
        MIME.put("jpeg", "image/jpeg");
        MIME.put("gif", "image/gif");
        MIME.put("webp", "image/webp");
        MIME.put("svg", "image/svg+xml");
        MIME.put("ico", "image/x-icon");
        MIME.put("woff", "font/woff");
        MIME.put("woff2", "font/woff2");
        MIME.put("ttf", "font/ttf");
        MIME.put("otf", "font/otf");
        MIME.put("txt", "text/plain");
        MIME.put("map", "application/json");
    }

    /**
     * 把 https://dsapp.local/&lt;path&gt; 映射到 assets/&lt;path&gt;。
     *
     * @param uri WebView 请求的地址；非本应用源返回 null（表示交给网络栈正常处理）
     * @return 本地资源响应；assets 里没有该路径时返回 404 文本响应
     */
    private WebResourceResponse serveAsset(Uri uri) {
        if (uri == null || !"dsapp.local".equals(uri.getHost())) return null;

        String path = uri.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) path = "/index.html";
        // 归一化，拒绝任何越出 assets 根的路径
        String rel = path.startsWith("/") ? path.substring(1) : path;
        if (rel.contains("..")) return notFound();

        try {
            InputStream in = getAssets().open(rel);
            // 入口 HTML 必须带上壳层脚本：主包是 defer，注入晚了首帧就会踩空（见类注释）
            if (ENTRY_HTML.equals(rel)) return htmlWithShell(rel, in);
            return localResponse(rel, in);
        } catch (IOException e) {
            bridgeLog("assets 里没有 " + rel);
            return notFound();
        }
    }

    /**
     * 包一层本地资源响应（统一 charset 与两条安全/缓存头）。
     *
     * @param rel  assets 内的相对路径，用来定 MIME
     * @param body 响应体，调用方负责关闭
     * @return 带响应头的本地资源响应
     */
    private WebResourceResponse localResponse(String rel, InputStream body) {
        WebResourceResponse res = new WebResourceResponse(mimeOf(rel), "utf-8", body);
        Map<String, String> h = new HashMap<>();
        // 资源文件名带 contenthash，可以放心长缓存；入口 html 必须每次校验
        h.put("Cache-Control", "no-cache");
        h.put("X-Content-Type-Options", "nosniff");
        res.setResponseHeaders(h);
        return res;
    }

    /**
     * 供入口 HTML，并把壳层脚本标签插到 &lt;head&gt; 最前面。
     *
     * 为什么在这里改而不是改 dist/index.html：dist 是前端产物，同一个文件还要能直接用
     * 浏览器打开（README 支持双击 index.html）；/shell.js 只有壳里才有，写进产物会变成
     * 网页形态的 404。放在供给层做，前端零改动、APK 内 assets 也保持原样。
     *
     * 编码：按 UTF-8 解码/编码，BOM（U+FEFF）会原样往返，其余字节不受影响。
     *
     * @param rel  assets 内的相对路径（即 index.html）
     * @param raw  assets 里的原始字节流，本方法内读完并关闭
     * @return 注入后的 HTML 响应；已插过或找不到可插位置时返回原文（不改动更好过改坏）
     */
    private WebResourceResponse htmlWithShell(String rel, InputStream raw) {
        byte[] original;
        try {
            original = readAll(raw);
        } catch (IOException e) {
            // 读失败就退回「原样供给」：页面仍能打开，只是没有提前注入的补丁
            // （返回空体会变成白屏 —— 那正是这次要修的症状，不能自己造一个）
            bridgeLog("读取入口 HTML 失败，改为原样供给：" + e);
            try {
                return localResponse(rel, getAssets().open(rel));
            } catch (IOException again) {
                bridgeLog("重新打开入口 HTML 也失败：" + again);
                return notFound();
            }
        }
        String html = new String(original, StandardCharsets.UTF_8);
        String patched = injectShellTag(html);
        if (patched == null) return localResponse(rel, new ByteArrayInputStream(original));
        byte[] body = patched.getBytes(StandardCharsets.UTF_8);
        bridgeLog("入口 HTML 已注入壳层脚本（" + original.length + " → " + body.length + " 字节）");
        return localResponse(rel, new ByteArrayInputStream(body));
    }

    /**
     * 把 {@link #SHELL_TAG} 插到 &lt;head ...&gt; 开标签之后。
     *
     * @param html 原始 HTML
     * @return 注入后的 HTML；已经插过、或没有任何可插的锚点时返回 null（表示保持原文）
     */
    private static String injectShellTag(String html) {
        if (html == null || html.indexOf(SHELL_MARK) >= 0) return null;
        int at = headInsertOffset(html);
        if (at < 0) return null;
        return html.substring(0, at) + SHELL_TAG + html.substring(at);
    }

    /**
     * 找出「插进去一定在主脚本之前」的偏移。
     *
     * 优先 &lt;head ...&gt; 开标签之后；万一产物没有 head，退到第一个 &lt;script 之前 ——
     * 仍然保证先于主包。两者都没有就不插（返回 -1）：宁可不补，也不要把标签塞进
     * &lt;!doctype&gt; 之前（那会把文档打成怪异模式）。
     *
     * @param html 原始 HTML
     * @return 插入偏移；无法安全插入时返回 -1
     */
    private static int headInsertOffset(String html) {
        int head = indexOfIgnoreCase(html, "<head", 0);
        if (head >= 0) {
            int close = html.indexOf('>', head);
            if (close > 0) return close + 1;
        }
        return indexOfIgnoreCase(html, "<script", 0);
    }

    /**
     * 忽略大小写的子串查找（String 只提供区分大小写的 indexOf）。
     *
     * @param haystack 被搜的串
     * @param needle   要找的子串
     * @param from     起始偏移
     * @return 首次出现的下标；找不到返回 -1
     */
    private static int indexOfIgnoreCase(String haystack, String needle, int from) {
        int last = haystack.length() - needle.length();
        for (int i = Math.max(from, 0); i <= last; i++) {
            if (haystack.regionMatches(true, i, needle, 0, needle.length())) return i;
        }
        return -1;
    }

    /**
     * 把流读干净并关闭。
     *
     * @param in 输入流，方法返回前一定关闭
     * @return 全部字节
     * @throws IOException 读取失败
     */
    private static byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, in.available()));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // 关不掉也没别的办法，字节已经读完了
            }
        }
    }

    private static String mimeOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) return "application/octet-stream";
        String ext = name.substring(dot + 1).toLowerCase();
        String m = MIME.get(ext);
        return m != null ? m : "application/octet-stream";
    }

    private WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "utf-8",
                new ByteArrayInputStream("404".getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * 用系统浏览器/邮件应用打开外部链接。
     *
     * @param u 目标地址；为 null 或协议不在 http/https/mailto 内时静默忽略
     *          （javascript:、intent: 之类一律不外发）
     */
    private void openExternally(Uri u) {
        if (u == null) return;
        String scheme = u.getScheme();
        if (scheme == null) return;
        if (!scheme.equals("http") && !scheme.equals("https") && !scheme.equals("mailto")) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception ignored) {
            // 没有可处理该链接的应用时静默忽略
        }
    }

    // ── 壳层补丁注入 ────────────────────────────────────────────────────────

    /**
     * 读取 assets/shell.js 并用 evaluateJavascript 注入当前页面（兜底通道）。
     *
     * 常规通道是 serveAsset 在入口 HTML 里插的 &lt;script src="/shell.js"&gt;：
     * 那条路径先于主包执行，能挡住首帧白屏。这里只是兜底，正常情况下是空转。
     * 失败只记日志，不影响主流程。
     */
    private void injectShell() {
        try (InputStream in = getAssets().open(SHELL_ASSET)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            String js = new String(out.toByteArray(), StandardCharsets.UTF_8);
            web.evaluateJavascript(js, null);
            bridgeLog("shell.js 已注入");
        } catch (Exception e) {
            bridgeLog("注入 shell.js 失败：" + e);
        }
    }

    // ── JS 桥 ───────────────────────────────────────────────────────────────

    /** 暴露给页面脚本的桥，注入名 __DS_BRIDGE__。 */
    public class Bridge {

        /** 供页面判断运行形态（浏览器里没有这个对象）。 */
        @JavascriptInterface
        public String platform() {
            return "android";
        }

        /**
         * 记录同步服务证书指纹（自签 HTTPS 的证书固定）。
         *
         * 调用链：设置页 → shell.js 的 window.__dsSync.setTlsPin()
         * → window.__DS_BRIDGE__.setSyncTlsPin() → 这里。
         *
         * 存储：同时写内存字段与 SharedPreferences("dsapp"/"sync_tls_pin")，
         * onCreate 时读回来、onReceivedSslError 用同一个值 —— 所以进程被杀再重启仍然有效。
         * 只存内存的话会表现为「昨天能同步，今天连不上」。
         *
         * @param fingerprint 64 位十六进制，可带冒号/空格（会去掉分隔符并转小写）；空串表示清除
         */
        @JavascriptInterface
        public void setSyncTlsPin(String fingerprint) {
            String normalized = fingerprint == null
                    ? ""
                    : fingerprint.replace(":", "").replace(" ", "").trim().toLowerCase();
            if (!normalized.isEmpty() && !normalized.matches("[0-9a-f]{64}")) {
                bridgeLog("忽略非法证书指纹：" + fingerprint);
                return;
            }
            syncTlsPin = normalized;
            getSharedPreferences(PREFS, MODE_PRIVATE)
                    .edit()
                    .putString("sync_tls_pin", normalized)
                    .apply();
            bridgeLog(normalized.isEmpty() ? "已清除同步证书指纹" : "已固定同步证书指纹");
        }

        @JavascriptInterface
        public String getSyncTlsPin() {
            return syncTlsPin;
        }

        /**
         * 按目标地址固定证书指纹（阶段 4 的多 pin 槽）。
         *
         * 调用链：设置页 → shell.js 的 window.__dsSync.setTlsPinFor(地址, 指纹)
         * → 这里。地址按 host:port 归一（省略端口按 443），与 getSyncTlsPinFor、
         * onReceivedSslError 用同一套规则。
         *
         * 为什么键里要带端口：同一台机器上的不同端口是不同的证书（本机 8788 与电脑
         * 7788 就常在同一网段的两个 IP 上，但端口也可能一样、IP 不同），
         * 只按主机名存会在「同一台电脑换了端口」时误放行。
         *
         * @param url         目标地址（https://host:port/… 或裸 host:port）
         * @param fingerprint 指纹，任意写法；空串 = 清掉这一格
         * @return true = 已写入；false = 地址解析不出来或指纹格式不对
         */
        @JavascriptInterface
        public boolean setSyncTlsPinFor(String url, String fingerprint) {
            String key = pinKey(url);
            if (key.isEmpty()) {
                bridgeLog("忽略无法解析的证书固定地址：" + url);
                return false;
            }
            boolean clearing = fingerprint == null || fingerprint.trim().isEmpty();
            if (clearing) {
                syncTlsPins.remove(key);
                persistSyncTlsPins();
                bridgeLog("已清除 " + key + " 的证书指纹");
                return true;
            }
            String normalized = normalizeFingerprint(fingerprint);
            if (normalized.isEmpty()) {
                bridgeLog("忽略非法证书指纹（" + key + "）：" + fingerprint);
                return false;
            }
            syncTlsPins.put(key, normalized);
            persistSyncTlsPins();
            bridgeLog("已固定 " + key + " 的证书指纹 " + shortFingerprint(normalized));
            return true;
        }

        /**
         * 读某个地址固定过的指纹（不回落到旧的单槽 —— 那个由 getSyncTlsPin 给）。
         *
         * @param url 目标地址
         * @return 规范指纹；没固定过时空串
         */
        @JavascriptInterface
        public String getSyncTlsPinFor(String url) {
            String key = pinKey(url);
            if (key.isEmpty()) return "";
            String pinned = syncTlsPins.get(key);
            return pinned == null ? "" : pinned;
        }

        // ── 手机当数据主机（阶段 3）────────────────────────────────────────
        //
        // 页面侧包装见 android/shell/shell.js 的 window.__dsHost，设置页那一层是
        // src/services/sync/phoneHost.ts。所有方法都返回 JSON **字符串**（状态或组响应），
        // 失败也返回 JSON，不抛异常 —— 桥方法抛异常在页面上表现为一个没有上下文的 EvalError。
        // 字段定义的唯一出处是 HostServer.Status#toJson 与各 HTTP 端点的响应体。

        /**
         * 打开数据主机（自签 HTTPS，仅 /api/health）。
         *
         * 同步阻塞到「已起来或已失败」为止；首次启动含 RSA 2048 密钥生成（0.3–1 s），
         * 之后从 SharedPreferences 目录里读回同一张证书，几乎瞬时。
         * 端口来自 intent extra hostPort 或上次落盘的值，默认 8788。
         *
         * @return 状态 JSON，例如 {"running":true,"port":8788,"certFingerprint":"…"}
         */
        @JavascriptInterface
        public String startHost() {
            return MainActivity.this.startHost();
        }

        /**
         * 关闭数据主机（端口随之释放）。
         *
         * @return 状态 JSON，running 应为 false
         */
        @JavascriptInterface
        public String stopHost() {
            return MainActivity.this.stopHost();
        }

        /**
         * 读状态，不改变任何东西。页面轮询用这个，不要靠 startHost 的返回值反复调。
         *
         * @return 状态 JSON
         */
        @JavascriptInterface
        public String getHostStatus() {
            return MainActivity.this.getHostStatus();
        }

        /**
         * 设置数据主机的主口令（设置页「主口令」那一栏）。
         *
         * 立即生效：鉴权与 health 的 tokenRequired 都是每个请求现读这个值（见 HostServer#setMasterToken）。
         * 空串 = 清除。会去掉首尾空白；太短（&lt;8）被拒 —— 拒绝时返回的状态里 error 带原因，
         * 页面据此提示，而不是「点了保存什么都没发生」。
         *
         * @param token 口令明文；空串表示清除
         * @return 状态 JSON（与 getHostStatus 同形，tokenRequired 反映新值）
         */
        @JavascriptInterface
        public String setHostMasterToken(String token) {
            String value = token == null ? "" : token.trim();
            if (!value.isEmpty() && value.length() < 8) {
                HostServer.Status rejected = hostStatusSnapshot();
                rejected.error = "主口令至少 8 位";
                bridgeLog("[host] 忽略过短的主口令（至少 8 位）");
                return rejected.toJson();
            }
            HostPrefs.setMasterToken(MainActivity.this, value);
            HostRuntime.setMasterToken(value);
            HostService.refreshNotification(MainActivity.this);
            bridgeLog(value.isEmpty() ? "[host] 已清除主口令" : "[host] 已设置主口令（长度 " + value.length() + "）");
            return getHostStatus();
        }

        /**
         * 改监听端口（设置页「端口」那一栏）。运行中会顺带重启监听。
         *
         * @param port 新端口（1024–65535）；非法时返回当前状态并在 error 里给原因
         * @return 状态 JSON
         */
        @JavascriptInterface
        public String setHostPort(int port) {
            return MainActivity.this.setHostPort(port);
        }

        /**
         * 当前组信息（设置页「同步组」那一栏）。
         *
         * @return {"ok":true,"group":{…}|null} 或 {"ok":false,"code":…,"error":…}
         */
        @JavascriptInterface
        public String hostGroup() {
            return HostRuntime.groupJson();
        }

        /**
         * 建组：本机作为第一台设备（canHost 固定 true），返回体与 POST /api/group/create 同形。
         *
         * 成功后把本机设备 id 与令牌落 SharedPreferences：设备 id 让界面重复建组时身份不变，
         * 令牌只签发一次（group.json 里只存 hash），丢了就再也拿不回来。
         *
         * @param deviceId   本机设备 id（页面传设置里那份，与客户端身份保持一致）
         * @param deviceName 设备显示名
         * @param groupName  组名（可空）
         * @return 与 POST /api/group/create 同形的 JSON；失败带 code
         */
        @JavascriptInterface
        public String hostCreateGroup(String deviceId, String deviceName, String groupName) {
            String json = HostRuntime.createGroupJson(deviceId, deviceName, groupName);
            try {
                JSONObject result = new JSONObject(json);
                if (result.optBoolean("ok", false)) {
                    HostPrefs.setDeviceId(MainActivity.this, deviceId == null ? "" : deviceId.trim());
                    String token = result.optString("deviceToken", "");
                    if (!token.isEmpty()) HostPrefs.setDeviceToken(MainActivity.this, token);
                    HostService.refreshNotification(MainActivity.this);
                }
            } catch (Exception parseFailure) {
                bridgeLog("[host] 建组响应解析失败：" + parseFailure);
            }
            return json;
        }

        /**
         * 生成一次性配对码（10 分钟有效），返回体与 POST /api/group/invite 同形。
         *
         * @return {"ok":true,"invite":{code,expiresAt},"certFingerprint":…,"pair":{…}} 或失败 JSON
         */
        @JavascriptInterface
        public String hostInvite() {
            return HostRuntime.inviteJson();
        }

        /**
         * 移除组里的设备（主机自己不能移除）。
         *
         * @param deviceId 目标设备 id
         * @return {"ok":true,"group":{…}} 或失败 JSON
         */
        @JavascriptInterface
        public String hostRevoke(String deviceId) {
            return HostRuntime.revokeJson(deviceId);
        }

        // ── 本机数据 ↔ 本机主机（阶段 4 方案 B）────────────────────────────
        //
        // 为什么在桥上做而不是让页面当自己主机的客户端：那要把设备令牌送进 JS、还会把
        // 证书 pin 钉成自己那张（本机就不能再连电脑 7788）。方案 B 只多两个显式动作，
        // 数据在原生侧直接读写 SyncStore（merge 规则与 /api/sync 同一套）。
        //
        // 去重：主机按 kind:id 主键 + LWW（updatedAt/device）合并，同一批记录推第二次
        // 全部落在 rejected 里，不产生重复；墓碑是普通记录，因此删除也能双向传递。
        // 这两个方法**不碰 TLS、不要令牌**：能调到桥的代码本来就在本机页面里。

        /**
         * 把页面 IndexedDB 里的记录推进主机（逐条 LWW 合并，幂等）。
         *
         * 参数是 JSON 字符串（跨 JNI 只传基本类型）：
         * {@code {"records":[…],"includeState":true}}。分批导入时除最后一批外传
         * {@code includeState:false}，可以把「合并后的全量」省掉，少传一大段。
         *
         * @param payload JSON 文本
         * @return 与 POST /api/host/import 同形的 JSON；
         *         主机没开时 {"ok":false,"code":"not_running",…}
         */
        @JavascriptInterface
        public String hostImportRecords(String payload) {
            return HostRuntime.importRecordsJson(payload);
        }

        /**
         * 把主机里的全量记录（含墓碑）导给页面。
         *
         * @return 与 GET /api/host/export（以及 GET /api/state）同形的 JSON；
         *         主机没开时 {"ok":false,"code":"not_running",…}
         */
        @JavascriptInterface
        public String hostExportState() {
            return HostRuntime.exportStateJson();
        }

        /**
         * 调起扫码界面（ScanActivity）。结果异步回到 window.__dsScan.onResult(json)：
         * 成功 {"ok":true,"raw":"…"}，失败 {"ok":false,"reason":"cancelled|permission|nocamera|timeout|error"}。
         *
         * **只回原始串，不在这里解析**：解析器只有一份（src/services/sync/pairing.ts），
         * 原生自己解析会立刻多出一份 scheme / 字母表 / 字段规则。见 shell.js 的 window.__dsScan。
         *
         * 必须切到 UI 线程：本方法在 WebView 的 JS 线程上被调用，而 startActivityForResult
         * 只能在拥有视图的线程上调（否则在部分 ROM 上直接抛）。
         */
        @JavascriptInterface
        public void startScan() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        startActivityForResult(new Intent(MainActivity.this, ScanActivity.class),
                                REQ_SCAN_QR);
                    } catch (Exception e) {
                        bridgeLog("调起扫码界面失败：" + e);
                        evalJs("window.__dsScan&&window.__dsScan.onResult("
                                + JSONObject.quote("{\"ok\":false,\"reason\":\"error\",\"detail\":"
                                        + JSONObject.quote(String.valueOf(e.getMessage())) + "}")
                                + ")");
                    }
                }
            });
        }

        @JavascriptInterface
        public void toast(final String msg) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
                }
            });
        }


        /**
         * 把页面里的导出内容交给系统文件选择器落盘。
         *
         * 用 Storage Access Framework 而不是"申请权限写公共目录"：
         *   - 零权限：API 29+ 走 MediaStore 不需要权限，API 26–28 写公共目录需要
         *     WRITE_EXTERNAL_STORAGE，且能否真写入还取决于系统有没有把 sdcard_rw
         *     组（gid 1015）加进进程组列表 —— 不少定制系统/模拟器不这么做，
         *     结果是"权限显示已授予、实际写入 Permission denied"。
         *   - SAF 在所有 API 19+ 行为一致，用户自己选位置，卸载也不会被清掉。
         *
         * @param name 建议的文件名（会被清洗掉路径分隔符）
         * @param mime MIME 类型，空则用 application/octet-stream
         * @param b64 文件内容的 base64（跨 JNI 只能传基本类型）
         * @return true 表示已受理；解码失败或超过体积上限时返回 false
         * @sideeffect 弹出系统文件选择器，结果在 onActivityResult 里写盘
         */
        @JavascriptInterface
        public boolean saveBase64(String name, String mime, String b64) {
            final String safe = safeName(name);
            final String type = cleanMime(mime);
            byte[] data;
            try {
                data = Base64.decode(b64 == null ? "" : b64, Base64.DEFAULT);
            } catch (Exception e) {
                bridgeLog("saveBase64 解码失败：" + e);
                return false;
            }
            if (data.length > MAX_SAVE_BYTES) {
                bridgeLog("saveBase64 超出上限：" + data.length);
                toastUi("导出内容过大（" + (data.length / 1024 / 1024) + " MB）");
                return false;
            }
            bridgeLog("saveBase64 " + safe + " " + data.length + " 字节, sdk="
                    + android.os.Build.VERSION.SDK_INT);
            pendingBytes = data;
            pendingName = safe;
            pendingMime = type;

            final Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(type);
            i.putExtra(Intent.EXTRA_TITLE, safe);
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        startActivityForResult(i, REQ_SAVE_DOCUMENT);
                    } catch (Exception e) {
                        pendingBytes = null;
                        toastUi("无法打开文件选择器：" + e.getMessage());
                    }
                }
            });
            return true;
        }
    }

    /**
     * 系统文件选择器的返回入口，两条链路共用：
     *   REQ_SAVE_DOCUMENT → 导出落盘
     *   REQ_PICK_FILE     → <input type=file> 选文件，回填给 WebView
     */
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == REQ_PICK_FILE) {
            // 先把 callback 摘下来再回调：本方法内部无论如何都要恰好结掉一次。
            ValueCallback<Uri[]> cb = filePathCallback;
            final boolean multiple = pendingFilePathMultiple;
            filePathCallback = null;
            pendingFilePathMultiple = false;
            if (cb == null) return;   // 已经被 cancelPendingFileChooser 结过了

            java.util.ArrayList<Uri> picked = new java.util.ArrayList<Uri>();
            if (resultCode == RESULT_OK && data != null) {
                // 两种形态都要处理：多选给 ClipData，单选给 data.getData()。
                // 个别 ROM 多选时也会把 getData() 填成第一项，故两者都收、末尾去重。
                android.content.ClipData clip = data.getClipData();
                if (clip != null) {
                    for (int k = 0; k < clip.getItemCount(); k++) {
                        android.content.ClipData.Item it = clip.getItemAt(k);
                        Uri u = it == null ? null : it.getUri();
                        if (u != null && !picked.contains(u)) picked.add(u);
                    }
                }
                Uri one = data.getData();
                if (picked.isEmpty() && one != null) picked.add(one);
            }

            // 用户取消（resultCode != RESULT_OK 或没带数据）时必须回 null：
            // 这是 WebView 的硬约定，漏掉它同一个 input 第二次点击就再也不会响。
            if (picked.isEmpty()) {
                bridgeLog("文件选择已取消");
                cb.onReceiveValue(null);
                return;
            }

            Uri[] out = new Uri[picked.size()];
            picked.toArray(out);
            if (!multiple && out.length > 1) out = new Uri[]{out[0]};   // 单选只交第一个
            bridgeLog("文件选择返回 " + out.length + " 项");
            cb.onReceiveValue(out);
            return;
        }

        if (requestCode == REQ_SCAN_QR) {
            // 扫码结果：只把原始串（或失败原因）回给页面，语义判断全在页面侧
            String json;
            String raw = (resultCode == RESULT_OK && data != null)
                    ? data.getStringExtra(ScanActivity.EXTRA_RAW) : null;
            if (raw != null && !raw.isEmpty()) {
                json = "{\"ok\":true,\"raw\":" + JSONObject.quote(raw) + "}";
            } else {
                String reason = (data == null) ? null : data.getStringExtra(ScanActivity.EXTRA_REASON);
                String detail = (data == null) ? null : data.getStringExtra(ScanActivity.EXTRA_DETAIL);
                if (reason == null) reason = ScanActivity.REASON_CANCELLED;
                StringBuilder sb = new StringBuilder();
                sb.append("{\"ok\":false,\"reason\":").append(JSONObject.quote(reason));
                if (detail != null && !detail.isEmpty()) {
                    sb.append(",\"detail\":").append(JSONObject.quote(detail));
                }
                sb.append('}');
                json = sb.toString();
            }
            bridgeLog("扫码结果回传：" + (raw != null ? "ok" : json));
            evalJs("window.__dsScan&&window.__dsScan.onResult(" + JSONObject.quote(json) + ")");
            return;
        }

        if (requestCode != REQ_SAVE_DOCUMENT) return;

        byte[] bytes = pendingBytes;
        pendingBytes = null;
        Uri uri = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
        if (uri == null) { toastUi("已取消保存"); return; }
        if (bytes == null) { toastUi("没有可保存的内容"); return; }

        // "wt" = 截断写入（write + truncate），否则覆盖短文件会残留尾部旧内容
        try (OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
            if (os == null) throw new IOException("无法打开目标文件");
            os.write(bytes);
            os.flush();
            toastUi("已保存：" + displayName(uri));
        } catch (Exception e) {
            toastUi("保存失败：" + e.getMessage());
        }
    }

    /**
     * 取回文件名，供 Toast 提示用。
     *
     * @param uri 系统选择器回传的 content:// 地址
     * @return 文件名；查不到时退回路径末段，再不行返回"文件"
     */
    private String displayName(Uri uri) {
        try (android.database.Cursor c = getContentResolver().query(
                uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        } catch (Exception ignored) { /* 取不到就用扩展名兜底 */ }
        String s = uri.getLastPathSegment();
        return s == null ? "文件" : s;
    }

    /** 只取主 mime，逗号参数（charset 等）丢掉。 */
    private static String cleanMime(String mime) {
        String m = mime == null ? "" : mime;
        int i = m.indexOf(';');
        if (i > 0) m = m.substring(0, i);
        m = m.trim();
        return m.isEmpty() ? "application/octet-stream" : m;
    }

    /** Toast 必须回 UI 线程。 */
    private void toastUi(final String msg) {
        bridgeLog("toast: " + msg);
        runOnUiThread(new Runnable() {
            @Override public void run() {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    /** 桥侧诊断日志。debug 模式下会随 JS 控制台一起进 logcat（tag: DSApp）。 */
    private void bridgeLog(String msg) {
        if (debugMode) android.util.Log.d("DSApp", "[bridge] " + msg);
    }

    /**
     * 在页面里执行一段脚本。
     *
     * 必须回 UI 线程：evaluateJavascript 只能在创建 WebView 的线程调用，
     * 而调用方（SSL 错误回调、扫码结果回传等）不一定在 UI 线程上。
     *
     * @param script 要执行的脚本；只用来做「通知」，大块数据由页面反过来取
     */
    private void evalJs(final String script) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web != null) {
                    web.evaluateJavascript(script, null);
                }
            }
        });
    }

    // ── <input type=file> 的支持代码 ─────────────────────────────────────────

    /**
     * 以「取消」结掉悬着的文件选择回调（幂等：没有悬着的就什么也不做）。
     *
     * 两处调用：用户重复点击时先结掉旧的；选择器起不来 / 页面销毁时兜底结掉。
     * 绝不能对同一个 callback 调用两次，所以这里先摘字段再回调。
     */
    private void cancelPendingFileChooser() {
        ValueCallback<Uri[]> cb = filePathCallback;
        filePathCallback = null;
        pendingFilePathMultiple = false;
        if (cb != null) cb.onReceiveValue(null);
    }

    /**
     * 把 FileChooserParams.getAcceptTypes() 折算成 Intent 用的 MIME 类型。
     *
     * 本项目的导入框 accept 是 ".zip,application/zip,application/x-zip-compressed"，
     * 这几种不是 image 开头，选择器只会把它们当"其它类型"，因此统一给通配 + EXTRA_MIME_TYPES，
     * 由系统再做过滤（部分 ROM 的选择器对 EXTRA_MIME_TYPES 支持不全，但都认通配）。
     *
     * 其余情况：没有 accept 或本身就是通配 → 通配不限制；全是 image/* → 合并成 image/*。
     * （本注释里不写通配符字面量：星号紧跟斜杠会提前关掉块注释。）
     */
    private static String pickerMime(String[] accept) {
        if (accept == null || accept.length == 0) return "*/*";
        boolean allImage = true;
        int n = 0;
        for (int k = 0; k < accept.length; k++) {
            String a = accept[k];
            if (a == null || a.trim().isEmpty()) continue;
            a = a.trim();
            if ("*/*".equals(a)) return "*/*";
            n++;
            if (!a.startsWith("image/")) allImage = false;
        }
        if (n == 0) return "*/*";
        return allImage ? "image/*" : "*/*";
    }

    /** 仅用于日志，把 acceptTypes 拼成一行。 */
    private static String joinAccept(String[] accept) {
        if (accept == null || accept.length == 0) return "(空)";
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < accept.length; k++) {
            if (k > 0) sb.append(',');
            sb.append(accept[k]);
        }
        return sb.toString();
    }

    /** 去掉路径分隔符等危险字符，避免文件名里出现路径穿越。 */
    private static String safeName(String name) {
        String n = (name == null || name.isEmpty()) ? "export.bin" : name;
        n = n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (n.isEmpty()) n = "export.bin";
        if (n.length() > 120) n = n.substring(0, 120);
        return n;
    }

    // ── 手机当数据主机（阶段 3：前台 Service）────────────────────────────────
    //
    // 三个公开方法（startHost / stopHost / getHostStatus）同时被三处调用：
    //   1. WebView 的 JS 桥（window.__DS_BRIDGE__）→ shell.js 的 window.__dsHost →
    //      设置页「手机主机」面板（阶段 3 ② 的正式入口）；
    //   2. adb：intent extra host=true|hostPort=… ，见 onCreate 与 onNewIntent（验收脚本用）；
    //   3. 调试悬浮按钮（intent extra hostPanel=true）。
    // 三处返回同一份 JSON（HostServer.Status#toJson），字段见那个类。
    //
    // 阶段 3 起监听器不再挂在本类上：实例由 HostRuntime 持有、生命周期由 HostService（前台
    // Service + 常驻通知）负责。所以 Activity 销毁不会带走主机，划掉任务也不会
    // （manifest 的 stopWithTask=false + START_STICKY 的系统重启）。

    /**
     * 把 WebView 包进一个带「主机开关」按钮的容器（只有 intent extra hostPanel=true 时才用）。
     *
     * 为什么还留着它：设置页要走 WebView 与桥，一旦前端打不出来就没法验原生；
     * 这枚按钮直接调本类的开关，是原生的最后一条独立通路（验收脚本就用它）。
     * 按钮压在页面顶栏之上，只在这个调试开关打开时存在，普通用户看不到它。
     *
     * @param content WebView
     * @return 带按钮的根容器
     */
    private View wrapWithHostPanel(WebView content) {
        FrameLayout root = new FrameLayout(this);
        root.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Button button = new Button(this);
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleHostFromPanel();
            }
        });
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        params.topMargin = dp(40);
        root.addView(button, params);
        hostPanelButton = button;
        return root;
    }

    /**
     * 把按钮文案刷成当前状态。没开面板（按钮不存在）时什么也不做。
     *
     * @sideeffect 切回 UI 线程设置按钮文本
     */
    private void updateHostPanel() {
        final Button button = hostPanelButton;
        if (button == null) return;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                HostServer.Status status = hostStatusSnapshot();
                button.setText(status.running
                        ? ("数据主机：开 :" + status.port + "（点此关闭）")
                        : "数据主机：关（点此开启）");
            }
        });
    }

    /** @param value dp 数 @return 对应像素（四舍五入，避免 0） */
    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    /**
     * 面板按钮的点击处理：开/关切换。
     *
     * @sideeffect 在 worker 线程里启停服务（首次启动要生成 RSA 私钥，不能占 UI 线程）
     */
    private void toggleHostFromPanel() {
        final boolean running = hostStatusSnapshot().running;
        new Thread(new Runnable() {
            @Override public void run() {
                if (running) {
                    stopHostFromUi();
                } else {
                    startHostFromUi();
                }
            }
        }, "ds-host-toggle").start();
    }

    /**
     * 打开主机并给用户一句结论（Toast）。供面板与 intent 两条入口用。
     *
     * @sideeffect 启动监听、写 SharedPreferences、弹 Toast
     */
    private void startHostFromUi() {
        // Android 13+ 才需要通知权限；拒绝也照常启动，只是系统不画常驻通知（降级而非失败）
        requestNotificationPermission();
        toastUi(hostSummary(hostStart()));
        updateHostPanel();
    }

    /**
     * 关闭主机并给用户一句结论。
     *
     * @sideeffect 关闭监听、弹 Toast
     */
    private void stopHostFromUi() {
        hostStop();
        toastUi("数据主机已停止");
        updateHostPanel();
    }

    /**
     * 状态 → 一句人话（Toast 用）。失败时把原因原样带出来，不吞。
     *
     * @param status 状态快照
     * @return 单行/两行文本
     */
    private String hostSummary(HostServer.Status status) {
        if (!status.running) {
            String error = status.error;
            return error == null || error.isEmpty() ? "数据主机未运行" : ("主机启动失败：" + error);
        }
        String fingerprint = status.certFingerprint == null ? "" : status.certFingerprint;
        String shortFingerprint = fingerprint.length() > 16 ? fingerprint.substring(0, 16) + "…" : fingerprint;
        String group = status.groupId == null || status.groupId.isEmpty()
                ? "未入组（只能本机引导建组）"
                : ("已入组 " + status.groupDevices + " 台，epoch " + status.groupEpoch);
        return "数据主机已启动：https://" + firstLanIp() + ":" + status.port
                + "\n证书指纹 " + shortFingerprint
                + "\n" + group;
    }

    /**
     * 本机第一个非回环 IPv4（只用于提示文案里的地址；拿不到就用 127.0.0.1）。
     *
     * @return IP 文本
     */
    private static String firstLanIp() {
        java.util.List<String> ips = SelfSignedCert.localIpv4Addresses();
        return ips.isEmpty() ? "127.0.0.1" : ips.get(0);
    }

    /**
     * 真正启动主机（同步、可阻塞）。首次调用会生成证书与私钥并落盘。
     *
     * 调用方必须在后台线程调用；返回值永远是状态快照，失败不抛异常
     * （原因在 status.error 里，例如「端口 8788 已被占用」）。
     *
     * @return 启动后的状态
     * @sideeffect 起监听线程、把端口与指纹写进 SharedPreferences
     */
    private HostServer.Status hostStart() {
        String previous = HostPrefs.fingerprint(this);
        // 实例归 HostRuntime；它负责「端口变了就重建」「启动失败不抛异常」
        HostServer.Status status = HostRuntime.start(HostPrefs.hostDir(this), hostPort,
                HostPrefs.masterToken(this), HostPrefs.localToken(this), new HostServer.Log() {
                    @Override
                    public void line(String line) {
                        bridgeLog("[host] " + line);
                    }
                });
        HostPrefs.persistStatus(this, status);
        if (status.running) {
            // 「想开着」落盘：系统杀掉进程后 START_STICKY 重建 Service 时靠它决定要不要恢复监听
            HostPrefs.setEnabled(this, true);
            // 前台 Service 接管生命周期（通知 + WakeLock + 系统重启后的恢复）
            HostService.ensureStarted(this, status.port);
            // 「已启动 + 指纹 + 监听地址 + 严格模式 + 组状态」由 HostServer 的 logger 打一行，
            // 这里只报 Activity 这一层独有的信息：证书被重建会把已配对设备全部挡在门外，
            // 必须让上层知道，而不是静默变成「连不上的玄学问题」。
            if (!previous.isEmpty() && !previous.equals(status.certFingerprint)) {
                bridgeLog("[host] 证书指纹变了：" + previous + " -> " + status.certFingerprint);
            }
        } else {
            bridgeLog("[host] 启动失败：" + status.error);
        }
        return status;
    }

    /**
     * 真正停止主机（幂等，不抛异常）。
     *
     * 顺序很重要：先把「用户不想开了」落盘，再停监听，最后结束前台 Service ——
     * 反过来的话，Service 的 onDestroy 可能在标记还没写下去之前就被触发，
     * 看起来像「刚关掉又被自己恢复起来了」。
     *
     * @return 停止后的状态
     * @sideeffect 关闭监听 socket 与工作线程、结束前台 Service（通知随之消失）
     */
    private HostServer.Status hostStop() {
        HostPrefs.setEnabled(this, false);
        HostServer.Status status = HostRuntime.stop();
        HostService.requestStop(this);
        hostPort = HostPrefs.port(this);
        return status != null ? status : HostServer.Status.stopped(hostPort, HostPrefs.fingerprint(this));
    }

    /**
     * 当前状态。没启动过也要给得出一份（端口与上次的指纹来自 HostPrefs），
     * 否则开关关闭时界面无从显示「上次用的是哪个端口、哪张证书」。
     *
     * @return 状态快照
     */
    private HostServer.Status hostStatusSnapshot() {
        HostServer.Status status = HostRuntime.snapshot();
        if (status != null) return status;
        return HostServer.Status.stopped(hostPort, HostPrefs.fingerprint(this));
    }

    /**
     * 改监听端口（设置页「端口」）。
     *
     * 端口不属于「主机是否运行」的一部分：关着的时候改端口只落盘，开着的时候顺带重启监听
     * （因为 SSLServerSocket 的端口是构造时定的，改不了）。重启失败（比如新端口被占）
     * 时，落盘值已经是新端口，状态里的 error 说明原因 —— 界面据此提示，不用猜。
     *
     * @param port 新端口（1024–65535）
     * @return 状态 JSON
     */
    public String setHostPort(int port) {
        if (port < 1024 || port > 65535) {
            HostServer.Status rejected = hostStatusSnapshot();
            rejected.error = "端口要在 1024–65535 之间";
            return rejected.toJson();
        }
        boolean wasRunning = hostStatusSnapshot().running;
        hostPort = port;
        HostPrefs.setPort(this, port);
        if (!wasRunning) {
            updateHostPanel();
            return HostServer.Status.stopped(port, HostPrefs.fingerprint(this)).toJson();
        }
        HostServer.Status status = hostStart();
        updateHostPanel();
        return status.toJson();
    }

    /**
     * Android 13+ 按需申请 POST_NOTIFICATIONS。
     *
     * 必须回 UI 线程：requestPermissions 只能在拥有视图的线程调，而调用方可能是
     * WebView 的桥线程或 adb 起的 worker。已经授权 / 平台不需要时静默返回。
     *
     * @sideeffect 可能弹出系统权限对话框（拒绝不影响主机功能，只是没有常驻通知）
     */
    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    return;
                }
                try {
                    requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},
                            REQ_POST_NOTIFICATIONS);
                } catch (Exception failure) {
                    bridgeLog("申请通知权限失败：" + failure);
                }
            }
        });
    }

    /**
     * 通知权限的申请结果。
     *
     * 被拒绝不是错误：前台服务照常运行，只是系统不画那条常驻通知（Android 13+ 的既定行为）。
     * 这一条必须写进日志，否则「通知没出现」会被误判成服务没起来。
     */
    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_POST_NOTIFICATIONS) return;
        boolean granted = results != null && results.length > 0
                && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
        bridgeLog(granted ? "通知权限已授予" : "通知权限被拒绝：主机照常运行，但系统不会显示常驻通知");
        if (granted) {
            // 权限到位后补画一次：Service 的 startForeground 可能早于用户点「允许」
            HostService.refreshNotification(this);
        }
    }

    /**
     * 打开数据主机，返回最新状态 JSON（JS 桥 / adb 用）。
     *
     * 同步阻塞：首次要生成 RSA 2048（手机上 0.3–1 s）。@JavascriptInterface 的调用跑在
     * WebView 的桥线程上，不占 UI 线程，所以这里不另开线程 —— 让调用方拿到「已启动」的
     * 确定结果，比拿到一个「正在启动」再轮询更好用。
     *
     * @return HostServer.Status 的 JSON
     */
    public String startHost() {
        requestNotificationPermission();
        HostServer.Status status = hostStart();
        updateHostPanel();
        return status.toJson();
    }

    /**
     * 关闭数据主机，返回最新状态 JSON。
     *
     * @return HostServer.Status 的 JSON
     */
    public String stopHost() {
        HostServer.Status status = hostStop();
        updateHostPanel();
        return status.toJson();
    }

    /**
     * 读当前状态（不启动、不停止），返回 JSON。
     *
     * @return HostServer.Status 的 JSON
     */
    public String getHostStatus() {
        return hostStatusSnapshot().toJson();
    }

    // ── 生命周期、返回键与配色 ───────────────────────────────────────────────

    /**
     * 返回键的页面判定脚本。
     *
     * 页面已消费这次按键（关下拉浮层 / 关弹窗 / 收起抽屉 / 会话页回列表）给 1，
     * 页面没有可回退的层级给 0，由原生决定 goBack 还是退出。
     *
     * 两个坑：
     *   1. 必须返回**数字**而不是字符串。evaluateJavascript 的结果按 JSON 编码回传，
     *      字符串会带上引号 —— 返回 '1' 时这里拿到的是 "\"1\""，与 "1" 永远不等。
     *   2. 外面套一层函数吃掉页面脚本的异常：抛错时结果是 null，这里折成 0，
     *      行为退化为「原生决定」，不会把返回键卡成按了没反应。
     */
    private static final String JS_BACK =
            "(function(){try{return window.__dsBack&&window.__dsBack()?1:0}catch(e){return 0}})()";

    /** 等页面回调的上限。页面卡住（渲染进程忙、脚本死循环）时也不至于让返回键彻底失灵。 */
    private static final long BACK_TIMEOUT_MS = 800L;

    /**
     * 这次返回键是否还在等页面回调。
     *
     * evaluateJavascript 是异步的，连按时每次都会重新问一遍页面：上一次的判定还没回来
     * 就再问一次，两个回调会各关一层，一次连按能把两层界面一起关掉。用它挡掉重复的按键。
     */
    private boolean backPending = false;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    /** 页面没在 BACK_TIMEOUT_MS 内回调时的兜底：当作「页面没处理」继续往下走。 */
    private final Runnable backTimeout = new Runnable() {
        @Override
        public void run() {
            if (!backPending) return;
            backPending = false;
            bridgeLog("返回键：页面未回调，按未处理兜底");
            resolveBack(false);
        }
    };

    /**
     * 系统返回键。先问页面（关浮层、关弹窗、收起抽屉、会话页回列表），
     * 页面说没处理才轮到原生：能 goBack 就 goBack，否则退出。
     *
     * 为什么必须问页面：本应用是单页应用、没有 history 路由，正常使用下 canGoBack()
     * 一直是 false，原生无从判断"该关哪个界面"。
     */
    @Override
    public void onBackPressed() {
        if (web == null) {
            super.onBackPressed();
            return;
        }
        if (backPending) return;   // 上一次的判定还在路上：这次丢掉，避免一次连按关两层
        backPending = true;
        uiHandler.postDelayed(backTimeout, BACK_TIMEOUT_MS);
        web.evaluateJavascript(JS_BACK, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                uiHandler.removeCallbacks(backTimeout);
                if (!backPending) return;   // 已经被超时兜底处理过了
                backPending = false;
                // 结果可能是 1 / 0 / true / false；字符串形态会带 JSON 引号，一起兼容
                String result = value == null ? "" : value.replace("\"", "").trim();
                bridgeLog("返回键：页面返回 " + result);
                resolveBack("1".equals(result) || "true".equals(result));
            }
        });
    }

    /**
     * 页面判定之后的收尾。
     *
     * @param handled 页面是否已消费这次返回键
     * @sideeffect handled 为 false 时可能调用 web.goBack()，或结束当前 Activity
     */
    private void resolveBack(boolean handled) {
        if (handled) return;
        // 页面没有可回退的层级：WebView 历史里还能退就退。正常使用走不到这一步
        // （页面不做 history 跳转），但万一页面里出现了可回退的历史，回退比直接退出更合理。
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        // 真正的退出：交给系统默认实现，保留返回键/返回手势的标准退出动画
        super.onBackPressed();
    }

    /**
     * 应用已经在跑时又收到一次启动 intent（launchMode=singleTop 不会重建 Activity）。
     *
     * 为什么必须有：开机/验收（阶段 1 起的同一套）都靠
     * `adb shell am start -n ds.app/.MainActivity --ez host true` 驱动，
     * 而这个 extra 只有走 onCreate 才会被读到 —— 应用已在前台时那条命令会变成空操作，
     * 表现为「脚本说启动了，实际没启动」。这里把同一套解析再做一次。
     *
     * 只认 host / hostPort 两个 extra；hostPanel 只在首次创建时才有意义（控件已经建好或没建），
     * 运行中打开它只记一条日志，不做热插入 —— 半路往视图树里塞按钮不值得。
     *
     * @param intent 新的启动 intent
     */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) return;
        setIntent(intent);
        int portArg = intent.getIntExtra("hostPort", 0);
        if (portArg >= 1024 && portArg <= 65535) hostPort = portArg;
        if (intent.getBooleanExtra("hostPanel", false) && hostPanelButton == null) {
            bridgeLog("[host] hostPanel 只在应用首次创建时生效，要看到开关请重启应用");
        }
        if (intent.getBooleanExtra("host", false)) {
            new Thread(new Runnable() {
                @Override public void run() {
                    startHostFromUi();
                }
            }, "ds-host-intent").start();
        }
        if (intent.getBooleanExtra("host", false) || intent.getBooleanExtra("hostPanel", false)) {
            requestNotificationPermission();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 深浅色跟随系统：只更新原生这一层的条形颜色，页面由前端自己切主题
        applyBarColors(isNight());
    }

    @Override
    protected void onDestroy() {
        // 阶段 3 起**不在这里停主机**：监听器归前台 Service（HostService）所有，
        // Activity 只是一个界面。用户按返回键退出、任务被划掉，主机都继续跑 ——
        // 要停止请看设置页的开关或通知上的「停止」按钮。
        uiHandler.removeCallbacks(backTimeout);
        backPending = false;
        pendingBytes = null;
        // 页面都没了，悬着的文件选择回调必须结掉，否则它对应的 input 会一直卡住
        cancelPendingFileChooser();
        if (web != null) {
            web.removeJavascriptInterface("__DS_BRIDGE__");
            web.destroy();
        }
        super.onDestroy();
    }

    /** 当前是否深色模式（与前端 prefers-color-scheme 同源）。 */
    private boolean isNight() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    /**
     * 按深浅色设置状态栏 / 导航栏 / WebView 底色，避免启动瞬间或旋转后闪白。
     *
     * @param night true 用深色底 + 浅色图标，false 用浅色底 + 深色图标
     * @sideeffect 修改窗口条形颜色与 systemUiVisibility
     */
    private void applyBarColors(boolean night) {
        int bg = getColor(R.color.app_bg);
        Window win = getWindow();
        win.setStatusBarColor(bg);
        win.setNavigationBarColor(bg);
        if (web != null) web.setBackgroundColor(bg);
        View decor = win.getDecorView();
        int flags = decor.getSystemUiVisibility();
        if (night) {
            flags = flags & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        } else {
            flags = flags | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        }
        decor.setSystemUiVisibility(flags);
    }
}
