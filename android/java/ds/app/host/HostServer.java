package ds.app.host;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * 手机当数据主机：TLS 监听 + 最小 HTTP/1.1 + 与电脑版逐字段一致的同步协议。
 *
 * 端点（与 sync-server/server.mjs 一一对应，字段/状态码/错误文案都对齐）
 * ============================================================
 *   GET   /                    协议身份与端点清单（不需要令牌）
 *   GET   /api/health          探活 + 统计（不需要令牌）
 *   GET   /api/state           全量记录（含墓碑）        ┐
 *   POST  /api/sync            推送变更 → 合并后回全量   ├ 需要设备令牌
 *   GET   /api/group           组信息（对外视图）        │
 *   POST  /api/group/create    建组（还没有组时）        │
 *   POST  /api/group/join      用一次性配对码加入        │
 *   POST  /api/group/invite    生成配对码（仅主机）      │
 *   POST  /api/group/host      换主机（epoch 必须匹配）  │
 *   POST  /api/group/revoke    移除设备（仅主机）        │
 *   POST  /api/host/import     本机页面把自己的记录推进来 ┐ 仅回环 + 本机口令
 *   GET   /api/host/export     把主机里的记录导给本机页面 ┘ （不是给局域网设备的）
 *   其它                       404 {ok:false, error:"未知端点: &lt;METHOD&gt; &lt;path&gt;"}
 * ============================================================
 *
 * /api/host/*（阶段 4）为什么单独一套鉴权
 * ======================================
 *   这两个端点是「同一台手机的页面 ↔ 同一台手机的主机」之间的搬数据通道（方案 B），
 *   语义上等价于本机界面点了下按钮，**不能**沿用「设备令牌 / 主口令」那套规则：
 *   页面为了自连还得把设备令牌拿到 JS 里存着，那等于把令牌摊开在 localStorage。
 *   所以另立一道更严的闸：必须是回环来源（peer.isLoopbackAddress）**且**带上
 *   本机内部口令（HostPrefs 生成、只在进程与本机 SharedPreferences 里流转）。
 *   两者缺一即 401 —— 局域网设备即使拿到口令也进不来（来源不是回环）。
 *   本机界面正常走桥（HostRuntime → localImportJson），根本不用 HTTP；
 *   这两个端点存在是为了「adb 转发 + curl」与桌面 JVM 对拍脚本能验它。
 *
 * 鉴权（与电脑版的差别是刻意收紧的，见 PHONE-HOST-P2.md 的已知差异清单）
 * =========================================================
 *
 * 鉴权（与电脑版的差别是刻意收紧的，见 PHONE-HOST-P2.md 的已知差异清单）
 * =========================================================
 *   - 令牌来源与电脑版完全一致：Authorization: Bearer &lt;令牌&gt; 或 X-Sync-Token 头。
 *   - 令牌有两种：设备令牌（group.json 里存 SHA-256，加入组时签发）与主口令（本机设置）。
 *   - 监听回环地址时按电脑版的规则逐条执行（便于桌面 JVM 上做协议对拍）。
 *   - 监听非回环（手机上就是 0.0.0.0）时进入「严格模式」：/api/* 里只放行
 *     GET /api/group、POST /api/group/join、以及「还没有组时来自本机回环的建组」，
 *     其余一律要求设备令牌或主口令 —— 局域网里任何设备都不能在没令牌的情况下读到数据。
 *   - /api/health 与 / 永远公开（只有协议身份、计数与证书指纹，没有会话内容）。
 *
 * 请求体
 * ======
 *   按 Content-Length 精确读取，上限 32 MB（与电脑版 MAX_BODY 一致），超限 413。
 *   不支持 Transfer-Encoding: chunked（WebView/fetch 带字符串体时总会给 Content-Length），
 *   见到 chunked 回 411，避免半截请求体被当成完整 JSON。
 *
 * 为什么不用 NanoHTTPD / Jetty
 * ===========================
 * 与整个仓库的口径一致：除了 android/libs 里那份 ZXing，不引任何第三方库。TLS 由 JDK 的 JSSE
 * 提供，HTTP 这一层只有「读请求行 + 读头 + 读体 + 回一份 JSON」，没有理由换来几百 KB 的 dex。
 *
 * 线程模型
 * ========
 * 一个 accept 线程 + 4 个 worker；每连接 30 秒读超时，回 Connection: close 后关闭（不做 keep-alive）。
 * **请求处理是串行的**（stateLock）：电脑版（Node）本身就是单线程，串行化既省掉一整类竞态，
 * 也让「同一串请求打到两端，结果逐字段一致」这件事成立。读请求体在锁外做，锁里不碰网络 I/O。
 *
 * 本类**不依赖 Android API**：桌面 JVM 能直接跑（tools/host-sync-check.ps1 会真的把手机这套
 * 代码起在电脑上，与电脑版 sync-server 发同一串请求逐字段对拍）。
 *
 * 端口：默认 8788（{@link #DEFAULT_PORT}），与电脑版 sync-server 的 7788 错开。
 */
public final class HostServer {

    /** 服务标识（状态展示用；/api/health 里不再有这个字段，与电脑版对齐）。 */
    public static final String SERVICE = "deepseek-chat-host";

    /** 应用侧版本号（进 Status，不进 /api/health —— 那里是协议版本 2）。 */
    public static final String VERSION = "0.2.0-p2";

    /** 默认端口。 */
    public static final int DEFAULT_PORT = 8788;

    /** 默认监听地址（手机：局域网可连）。 */
    public static final String DEFAULT_BIND = "0.0.0.0";

    /** 单个连接的最长读等待（毫秒）：卡住的客户端不能一直占着 worker。 */
    private static final int SO_TIMEOUT_MS = 30000;

    /** 请求头上限（电脑版是 Node 默认 16KB → 431，这里 8KB → 400，见差异清单）。 */
    private static final int MAX_HEAD_BYTES = 8192;

    /** 并发处理连接数。 */
    private static final int WORKERS = 4;

    /** 监听 backlog。 */
    private static final int BACKLOG = 16;

    /** Android WebView 外壳加载页面的虚拟源（与电脑版同一个常量）。 */
    private static final String WEBVIEW_ORIGIN = "https://dsapp.local";

    /** 回环来源主机名（Origin 白名单用；端口不限）。 */
    private static final Set<String> LOOPBACK_ORIGIN_HOSTS = new HashSet<String>(
            Arrays.asList("127.0.0.1", "localhost", "[::1]", "::1"));

    /** 回环监听地址（用于判定要不要进严格模式）。 */
    private static final Set<String> LOOPBACK_BIND = new HashSet<String>(
            Arrays.asList("127.0.0.1", "localhost", "[::1]", "::1"));

    /** Authorization: Bearer &lt;token&gt;。 */
    private static final Pattern BEARER = Pattern.compile("^Bearer\\s+(.*)$", Pattern.CASE_INSENSITIVE);

    /** 401 的文案：与电脑版逐字一致（客户端会原样显示给用户）。 */
    private static final String UNAUTHORIZED = "需要访问凭证：Authorization: Bearer <设备令牌或口令> / X-Sync-Token";

    /** 本机内部路由：本机页面把自己的记录推进主机（阶段 4 方案 B）。 */
    public static final String LOCAL_IMPORT_PATH = "/api/host/import";

    /** 本机内部路由：把主机里的记录导给本机页面。 */
    public static final String LOCAL_EXPORT_PATH = "/api/host/export";

    /** /api/host/* 的 401 文案（与外部设备那条分开，免得把人往「设备令牌」上引）。 */
    private static final String LOCAL_UNAUTHORIZED =
            "本机内部端点：只接受本机回环请求，且要带本机内部口令";

    /** 403 的文案：与电脑版逐字一致。 */
    private static final String ORIGIN_DENIED = "来源不在白名单";

    /** 日志出口（MainActivity 接到 logcat；桌面工具接到 stdout）。 */
    public interface Log {

        /**
         * 记一行日志。
         *
         * @param line 文本（不含时间戳）
         */
        void line(String line);
    }

    /** 数据目录（cert.pem / key.pem / sync-data.json / group.json 都在这里）。 */
    private final File dataDir;

    /** 监听端口。 */
    private final int port;

    private final Object lock = new Object();

    /** 保护「组 + 记录库 + 请求处理」的状态锁（串行化请求处理，见类注释）。 */
    private final Object stateLock = new Object();

    private volatile String bindAddress = DEFAULT_BIND;

    private volatile String masterToken = "";

    /**
     * 本机内部口令（阶段 4）：只有 {@link #LOCAL_IMPORT_PATH} / {@link #LOCAL_EXPORT_PATH} 认它。
     *
     * 与 {@link #masterToken} 的区别：主口令是「人手输入、给局域网设备当管理员」，
     * 这个是「设备自己生成、只有本机回环能用」，所以它根本不构成一条远程入口。
     * 空串表示还没就绪 —— 那时本机路由一律 401（fail closed），绝不退化成「不要口令」。
     */
    private volatile String localToken = "";

    private volatile String publicHost = "";

    private volatile Log logger;

    private SSLServerSocket serverSocket;

    private Thread acceptThread;

    private ExecutorService workers;

    private SelfSignedCert.CertBundle cert;

    private SyncStore store;

    private HostGroup group;

    private volatile boolean running;

    private volatile String lastError = "";

    private volatile long startedAt;

    private volatile long requestCount;

    /**
     * @param dataDir 数据目录（证书、同步数据、组信息都在这里；不存在会创建）
     * @param port    监听端口；≤0 时用 {@link #DEFAULT_PORT}
     */
    public HostServer(File dataDir, int port) {
        this.dataDir = dataDir;
        this.port = port > 0 ? port : DEFAULT_PORT;
    }

    /** @return 监听端口 */
    public int port() {
        return port;
    }

    /** @return 是否正在监听 */
    public boolean isRunning() {
        return running;
    }

    /**
     * 设置监听地址（必须在 start() 之前调用）。
     *
     * @param address 监听地址；空/null 用 {@link #DEFAULT_BIND}
     */
    public void setBindAddress(String address) {
        this.bindAddress = address == null || address.trim().isEmpty() ? DEFAULT_BIND : address.trim();
    }

    /** @return 当前监听地址 */
    public String bindAddress() {
        return bindAddress;
    }

    /**
     * 设置主口令（空串 = 不设主口令）。
     *
     * 主口令是「还没建组时怎么把第一台设备加进来」的兜底手段：带上它就等于本机管理员。
     * **运行中调用同样立即生效**：鉴权与 health/tokenRequired 都是每个请求现读这个字段
     * （阶段 2 的注释写成「必须 start() 之前调用」是错的，阶段 3 的设置页要能改口令才发现）。
     *
     * @param token 主口令明文（首尾空白会被去掉）
     */
    public void setMasterToken(String token) {
        this.masterToken = token == null ? "" : token.trim();
    }

    /**
     * 设置本机内部口令（阶段 4 的 /api/host/* 用；空串 = 关掉这两个端点）。
     *
     * 调用方是 {@code ds.app.HostPrefs}（首用时随机生成 32 位十六进制并落 SharedPreferences），
     * 经 {@code HostRuntime.start(…)} 传进来。运行中改同样立即生效（每个请求现读）。
     *
     * @param token 口令明文
     */
    public void setLocalToken(String token) {
        this.localToken = token == null ? "" : token.trim();
    }

    /**
     * 设置对外地址（--public-host 语义；空串 = 自动枚举网卡）。
     *
     * @param host 形如 192.168.1.10:8788
     */
    public void setPublicHost(String host) {
        this.publicHost = host == null ? "" : host.trim();
    }

    /**
     * 设置日志出口（可为 null）。
     *
     * @param log 日志实现
     */
    public void setLogger(Log log) {
        this.logger = log;
    }

    /** @return 是否处在严格模式（监听非回环地址） */
    public boolean isStrictAuth() {
        return strictAuth();
    }

    /**
     * 启动：确保证书就绪 → 读数据与组 → 建 SSLContext → 绑定端口 → 起 accept 线程。
     *
     * 幂等：已经跑着就直接返回当前状态。失败不抛异常（端口占用是用户级错误，不是 bug），
     * 原因写进 status().error。
     *
     * @return 启动后的状态快照
     */
    public Status start() {
        synchronized (lock) {
            if (running && serverSocket != null) return snapshot();
            lastError = "";
            try {
                if (!dataDir.isDirectory() && !dataDir.mkdirs() && !dataDir.isDirectory()) {
                    throw new IOException("建不了数据目录：" + dataDir);
                }
                if (cert == null) {
                    cert = SelfSignedCert.loadOrCreate(dataDir, SelfSignedCert.DEFAULT_COMMON_NAME,
                            SelfSignedCert.DEFAULT_VALID_DAYS, SelfSignedCert.DEFAULT_KEY_BITS);
                }
                if (store == null) store = new SyncStore(new File(dataDir, SyncStore.DATA_FILE));
                if (group == null) group = new HostGroup(new File(dataDir, HostGroup.GROUP_FILE));
                // 每次启动都重读：应用可能在停机期间被改过数据/换过组
                store.load();
                group.load();
                SSLServerSocket socket = (SSLServerSocket) sslContext(cert)
                        .getServerSocketFactory().createServerSocket();
                socket.setReuseAddress(true);
                InetSocketAddress endpoint = bindAddress.isEmpty()
                        ? new InetSocketAddress(port)
                        : new InetSocketAddress(bindAddress, port);
                socket.bind(endpoint, BACKLOG);
                // 只做服务端认证：客户端不持证书，凭设备令牌说话
                socket.setNeedClientAuth(false);
                serverSocket = socket;
                running = true;
                startedAt = System.currentTimeMillis();
                requestCount = 0;
                workers = Executors.newFixedThreadPool(WORKERS, new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable runnable) {
                        Thread thread = new Thread(runnable, "ds-host-worker");
                        thread.setDaemon(true);
                        return thread;
                    }
                });
                acceptThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        acceptLoop();
                    }
                }, "ds-host-accept");
                // daemon：主机线程绝不能拖住进程退出（桌面工具里就是靠这个正常结束 JVM）
                acceptThread.setDaemon(true);
                acceptThread.start();
                log("已启动 " + bindAddress + ":" + port + " 指纹 "
                        + (cert == null ? "" : cert.fingerprint)
                        + "（" + (strictAuth() ? "严格：业务端点需要设备令牌" : "回环：按电脑版规则")
                        + (group.exists() ? "，已入组 " + group.deviceCount() + " 台" : "，未入组") + "）");
                return snapshot();
            } catch (Exception failure) {
                lastError = describe(failure);
                closeQuietlyLocked();
                log("启动失败：" + lastError);
                return snapshot();
            }
        }
    }

    /**
     * 停止：关监听 socket（会让阻塞中的 accept 抛异常退出）、收 worker、把数据落盘、清状态。
     *
     * 幂等且不抛异常 —— 它在 onDestroy、开关关闭、启动失败清理这三处都会被调。
     */
    public void stop() {
        synchronized (lock) {
            boolean wasRunning = running;
            running = false;
            closeQuietlyLocked();
            if (store != null) {
                store.close();
            }
            if (wasRunning) log("已停止 " + port);
        }
    }

    /**
     * 当前状态快照。可以在任意线程调用（内部只读 volatile / 加锁读）。
     *
     * @return 状态
     */
    public Status snapshot() {
        Status status = new Status();
        status.running = running;
        status.service = SERVICE;
        status.version = VERSION;
        status.port = port;
        status.bindAddress = bindAddress;
        status.strictAuth = strictAuth();
        status.requests = requestCount;
        status.startedAt = startedAt;
        status.error = lastError;
        status.tokenRequired = !masterToken.isEmpty();
        if (cert != null) {
            status.certFingerprint = cert.fingerprint;
            status.certSubject = cert.subjectDn;
            status.certSan = cert.subjectAltNames;
            status.certExpiresAt = cert.notAfterMillis;
            status.certCreated = cert.created;
        }
        if (group != null) {
            status.groupId = group.groupId() == null ? "" : group.groupId();
            status.groupHostDeviceId = group.hostDeviceId() == null ? "" : group.hostDeviceId();
            status.groupDevices = group.deviceCount();
            status.groupEpoch = group.epoch();
        }
        if (store != null) {
            status.records = store.size();
            status.dataFile = store.file().getAbsolutePath();
        }
        if (group != null) status.groupFile = group.file().getAbsolutePath();
        return status;
    }

    // ── 启动/停止的内部实现 ────────────────────────────────────────────────

    /**
     * 把自签证书 + 私钥装进内存 KeyStore，做成只含服务端密钥的 SSLContext。
     *
     * @param bundle 证书与私钥
     * @return 服务端 SSLContext
     * @throws Exception KeyStore / KeyManager 初始化失败（平台能力缺失才会发生）
     */
    private static SSLContext sslContext(SelfSignedCert.CertBundle bundle) throws Exception {
        char[] password = "ds-host".toCharArray();
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("host", bundle.privateKey, password,
                new java.security.cert.Certificate[]{bundle.certificate});
        KeyManagerFactory keyManagers =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keyStore, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), null, null);
        return context;
    }

    /** 关闭 socket 与线程池（调用方必须持有 lock）。 */
    private void closeQuietlyLocked() {
        SSLServerSocket socket = serverSocket;
        serverSocket = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 关不掉也无所谓：下面还会把线程收掉
            }
        }
        Thread thread = acceptThread;
        acceptThread = null;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(1000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        ExecutorService pool = workers;
        workers = null;
        if (pool != null) {
            pool.shutdownNow();
            try {
                pool.awaitTermination(1000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** accept 循环：关掉监听 socket 会让 accept 抛 IOException，那就是退出信号。 */
    private void acceptLoop() {
        while (true) {
            SSLServerSocket socket;
            synchronized (lock) {
                socket = serverSocket;
                if (!running || socket == null) return;
            }
            SSLSocket client;
            try {
                client = (SSLSocket) socket.accept();
            } catch (IOException failure) {
                if (!running) return;
                lastError = "accept: " + failure;
                sleepQuietly(50);
                continue;
            }
            ExecutorService pool;
            synchronized (lock) {
                pool = workers;
            }
            if (pool == null) {
                closeQuietly(client);
                return;
            }
            try {
                pool.execute(new Task(client));
            } catch (Exception rejected) {
                // 线程池已关（正在 stop）或队列满：丢掉这个连接，别把异常抛进 accept 循环
                closeQuietly(client);
            }
        }
    }

    /** 一个连接一个任务：读完请求就回一份 JSON，然后关闭（不做 keep-alive）。 */
    private final class Task implements Runnable {

        private final SSLSocket socket;

        Task(SSLSocket socket) {
            this.socket = socket;
        }

        @Override
        public void run() {
            try {
                serve(socket);
            } catch (Exception failure) {
                // 客户端提前断开、TLS 握手失败之类都是常态，不是服务端错误
                lastError = "serve: " + failure;
            } finally {
                closeQuietly(socket);
            }
        }
    }

    // ── 一个请求的生命周期 ─────────────────────────────────────────────────

    /** 解析出来的请求。 */
    private static final class Req {

        String method = "";

        String path = "";

        final Map<String, String> headers = new LinkedHashMap<String, String>();

        byte[] body = new byte[0];

        boolean peerLoopback;

        /** @param name 头名（小写） @return 值；没有时 null */
        String header(String name) {
            return headers.get(name);
        }

        /** @return body 的 UTF-8 文本 */
        String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }

        /** @return 走的是不是 HEAD（只发头不发体） */
        boolean isHead() {
            return "HEAD".equals(method);
        }
    }

    /** 要回给客户端的响应。 */
    private static final class Res {

        int status;

        String body = "";

        /** 来源是否通过白名单（决定回不回 Access-Control-Allow-Origin）。 */
        boolean originAllowed = true;

        /** 需要回显的 Origin（没有就是 null）。 */
        String origin;

        Res(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    /**
     * 解析一个请求并回响应。
     *
     * @param socket 已建立的 TLS 连接
     * @throws IOException 读写失败（客户端断开）
     */
    private void serve(SSLSocket socket) throws IOException {
        socket.setSoTimeout(SO_TIMEOUT_MS);
        InputStream in = socket.getInputStream();
        byte[] headBytes = readHead(in);
        if (headBytes == null || headBytes.length == 0) return;
        requestCount++;
        int headEnd = findHeadEnd(headBytes);
        if (headEnd < 0) {
            // 头没读完就超上限：直接拒绝，别把半截头当请求
            write(socket, new Res(400, jsonError("bad_request")), false);
            return;
        }
        Req req = new Req();
        req.peerLoopback = isLoopback(socket.getInetAddress());
        String headText = new String(headBytes, 0, headEnd, StandardCharsets.ISO_8859_1);
        if (!parseHead(req, headText)) {
            write(socket, new Res(400, jsonError("bad_request")), false);
            return;
        }
        // 来源闸：不在白名单的源一律 403 且不回 CORS 头（浏览器据此连响应体都读不到）
        String origin = req.header("origin");
        req.headers.put("origin", origin);
        Res res;
        try {
            res = handle(socket, req, headBytes, headEnd, in);
        } catch (IllegalArgumentException bad) {
            // 服务端自己的值（配对串的 host/code/指纹）不合法：这是代码问题，回 500 别装作没事
            lastError = "internal: " + bad.getMessage();
            res = new Res(500, jsonError("internal"));
        }
        write(socket, res, req.isHead());
    }

    /**
     * 分发一个请求（读体 + 鉴权 + 路由）。
     *
     * @param socket    连接（回 100-continue 要用到输出流）
     * @param req       请求（头部已解析）
     * @param headBytes 已读到的原始字节（可能含请求体开头）
     * @param headEnd   请求头结束位置
     * @param in        连接输入流（读剩余请求体用）
     * @return 响应
     * @throws IOException 读请求体失败（客户端断开）
     */
    private Res handle(SSLSocket socket, Req req, byte[] headBytes, int headEnd, InputStream in)
            throws IOException {
        String origin = req.header("origin");
        boolean allowed = originAllowed(origin, req.header("host"));
        if (!allowed) {
            Res res = new Res(403, jsonErrorText(ORIGIN_DENIED));
            res.originAllowed = false;
            res.origin = origin;
            return res;
        }
        if ("OPTIONS".equals(req.method)) {
            Res res = new Res(204, "");
            res.origin = origin;
            return res;
        }
        // 请求体：按 Content-Length 精确读（超限 413；chunked 不支持 → 411）
        String contentLength = req.header("content-length");
        String transferEncoding = req.header("transfer-encoding");
        if (transferEncoding != null && transferEncoding.toLowerCase(Locale.ROOT).contains("chunked")) {
            return withOrigin(new Res(411, jsonErrorText("需要 Content-Length，不支持 chunked 请求体")), origin);
        }
        long length = 0L;
        if (contentLength != null && !contentLength.trim().isEmpty()) {
            try {
                length = Long.parseLong(contentLength.trim());
            } catch (NumberFormatException bad) {
                return withOrigin(new Res(400, jsonError("bad_request")), origin);
            }
            if (length < 0) return withOrigin(new Res(400, jsonError("bad_request")), origin);
        }
        if (length > SyncRecords.MAX_BODY) {
            // 超限立刻拒：手机上不能为了判定「太大」先把 32MB 收进内存
            // （电脑版是收满 32MB 才断开，见 PHONE-HOST-P2.md 的已知差异清单）
            return withOrigin(new Res(413, jsonErrorText("请求体过大")), origin);
        }
        String expect = req.header("expect");
        if (expect != null && expect.toLowerCase(Locale.ROOT).contains("100-continue")) {
            // curl 对 >1KB 的体会带 Expect: 100-continue 并等最多 1 秒；电脑版（Node）会自动回，
            // 这里显式回同一句，避免每次大请求白等一秒
            OutputStream interim = socket.getOutputStream();
            interim.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            interim.flush();
        }
        req.body = readBody(in, headBytes, headEnd, (int) length);

        // ── 鉴权与路由：串行（与电脑版的单线程语义一致）──
        synchronized (stateLock) {
            return withOrigin(dispatch(req), origin);
        }
    }

    /**
     * 路由分发（调用方已持有 {@link #stateLock}）。
     *
     * @param req 请求（头部与请求体都已就位）
     * @return 响应
     */
    private Res dispatch(Req req) {
        String method = req.method;
        String path = req.path;
        boolean isApi = path.startsWith("/api/");
        HostGroup.Auth auth = group.authenticate(presentedToken(req), masterToken);
        boolean openGroupRoute = isOpenGroupRoute(req, isApi);
        boolean requireAuth;
        if (strictAuth()) {
            // 严格模式：/api/* 里只留「探活」与「引导」两类不要令牌 —— health 必须永远公开，
            // 否则客户端连「这台主机在不在」都问不出来（阶段 2 对拍时真踩过这条）
            requireAuth = isApi && !openGroupRoute && !"/api/health".equals(path) && auth == null;
        } else {
            // 与电脑版逐条一致（strictAuth=false 时用：桌面上的协议对拍走这条路）
            boolean groupProtected = "/api/state".equals(path) || "/api/sync".equals(path)
                    || (path.startsWith("/api/group/") && !openGroupRoute);
            requireAuth = (!masterToken.isEmpty() && isApi && !openGroupRoute && auth == null)
                    || (masterToken.isEmpty() && group.exists() && groupProtected && auth == null);
        }
        // 本机内部路由判在外面：它们的鉴权口径完全不同（回环 + 本机口令，不看设备令牌），
        // 塞进上面那套 requireAuth 很容易写成「局域网设备也能读全量」
        if (isLocalHostRoute(path, method)) {
            return handleLocalHostRoute(req);
        }
        if (requireAuth) {
            return new Res(401, jsonErrorText(UNAUTHORIZED));
        }
        if (auth != null) group.touchDevice(auth.device);

        if ("/".equals(path) && "GET".equals(method)) {
            return new Res(200, rootJson());
        }
        if ("/api/group".equals(path) && "GET".equals(method)) {
            Map<String, Object> body = new LinkedHashMap<String, Object>();
            body.put("ok", Boolean.TRUE);
            body.put("group", group.publicGroup());
            return json(200, body);
        }
        if ("/api/group/create".equals(path) && "POST".equals(method)) {
            return handleCreate(req, auth);
        }
        if ("/api/group/join".equals(path) && "POST".equals(method)) {
            return handleJoin(req, auth);
        }
        if ("/api/group/invite".equals(path) && "POST".equals(method)) {
            return handleInvite(req, auth);
        }
        if ("/api/group/host".equals(path) && "POST".equals(method)) {
            return handleHost(req, auth);
        }
        if ("/api/group/revoke".equals(path) && "POST".equals(method)) {
            return handleRevoke(req, auth);
        }
        if ("/api/health".equals(path) && "GET".equals(method)) {
            return new Res(200, healthJson());
        }
        if ("/api/state".equals(path) && "GET".equals(method)) {
            Map<String, Object> body = new LinkedHashMap<String, Object>();
            body.put("ok", Boolean.TRUE);
            body.put("format", SyncRecords.FORMAT);
            body.put("version", Long.valueOf(SyncRecords.VERSION));
            body.put("time", Long.valueOf(System.currentTimeMillis()));
            body.put("records", store.allRecords());
            return json(200, body);
        }
        if ("/api/sync".equals(path) && "POST".equals(method)) {
            return handleSync(req, auth);
        }
        return new Res(404, jsonErrorText("未知端点: " + method + " " + path));
    }

    // ── 本机内部端点（阶段 4：本机页面 ↔ 本机主机）──────────────────────────

    /**
     * 这个请求是不是本机内部路由（/api/host/import 或 /api/host/export）。
     *
     * @param path   请求路径
     * @param method 请求方法
     * @return true = 交给 {@link #handleLocalHostRoute(Req)}
     */
    private static boolean isLocalHostRoute(String path, String method) {
        if (LOCAL_IMPORT_PATH.equals(path)) return "POST".equals(method);
        if (LOCAL_EXPORT_PATH.equals(path)) return "GET".equals(method);
        return false;
    }

    /**
     * 本机内部路由的分发：先过「回环 + 本机口令」这道闸，再走与桥共用同一份实现。
     *
     * 调用方必须已持有 {@link #stateLock}（dispatch 就是这么做的）。
     *
     * @param req 请求
     * @return 响应
     */
    private Res handleLocalHostRoute(Req req) {
        if (localToken.isEmpty() || !req.peerLoopback
                || !localToken.equals(presentedToken(req))) {
            return new Res(401, jsonErrorText(LOCAL_UNAUTHORIZED));
        }
        if (LOCAL_IMPORT_PATH.equals(req.path)) {
            return doImport(req.bodyText());
        }
        return doExport();
    }

    /**
     * 导入一批记录：逐条 LWW 合并进主机（与 POST /api/sync 的合并规则完全同一套）。
     *
     * 为什么页面的「首次全量导入」能安全地重复调用：合并判据是记录级 LWW
     * （{@link SyncRecords#compare}），同一批记录推第二次全部落在 rejected 里，
     * 不会产生重复记录 —— 去重靠的是「kind:id 主键 + updatedAt/device 的 LWW」，
     * 不需要另存一份「推过哪些」的账。墓碑（deletedAt 非空）同样是普通记录，
     * 因此删除也能双向传递、不会被旧数据复活。
     *
     * 调用方必须已持有 {@link #stateLock}。
     *
     * @param bodyText 请求体：{@code {"records":[…],"includeState":true}}，
     *                 或直接一个记录数组（等价于 includeState=true）
     * @return 200 {@code {ok, accepted, rejected, collapsed, total[, records]}}
     *         / 400 坏 JSON、缺 records、某条记录不合法
     */
    private Res doImport(String bodyText) {
        List<Object> incomingRaw;
        boolean includeState = true;
        try {
            Object parsed = Json.parse(bodyText);
            incomingRaw = Json.asArray(parsed);
            if (incomingRaw == null) {
                Map<String, Object> payload = Json.asObject(parsed);
                if (payload == null) {
                    return new Res(400, jsonErrorText("请求体要是 {records:[…]} 或 […]"));
                }
                if (payload.containsKey("format") && !SyncRecords.FORMAT.equals(payload.get("format"))) {
                    return new Res(400, jsonErrorText("同步协议不匹配"));
                }
                incomingRaw = Json.asArray(payload.get("records"));
                if (incomingRaw == null) {
                    return new Res(400, jsonErrorText("records 必须是数组"));
                }
                Boolean flag = Json.bool(payload, "includeState");
                includeState = flag == null || flag.booleanValue();
            }
        } catch (Json.ParseException bad) {
            return new Res(400, jsonErrorText("请求体不是合法 JSON：" + bad.getMessage()));
        }
        List<Map<String, Object>> incoming = new ArrayList<Map<String, Object>>(incomingRaw.size());
        for (int i = 0; i < incomingRaw.size(); i++) {
            Map<String, Object> record = SyncRecords.normalize(incomingRaw.get(i));
            if (record == null) {
                return new Res(400, jsonErrorText("records[" + i + "] 不是合法记录"));
            }
            incoming.add(record);
        }
        int[] applied = store.push(incoming);
        int collapsed = store.collapseDeletedSessions();
        // 只有「这一批把一轮推完了」才强制落盘：分批导入时每批都整份重写文件太浪费，
        // 但一轮结束必须落下去 —— 页面可能随后就被系统杀掉，去抖窗口里丢掉的是整轮数据
        if (includeState) {
            store.flush();
        }
        Map<String, Object> response = new LinkedHashMap<String, Object>();
        response.put("ok", Boolean.TRUE);
        response.put("format", SyncRecords.FORMAT);
        response.put("version", Long.valueOf(SyncRecords.VERSION));
        response.put("time", Long.valueOf(System.currentTimeMillis()));
        response.put("accepted", Integer.valueOf(applied[0]));
        response.put("rejected", Integer.valueOf(applied[1]));
        response.put("collapsed", Integer.valueOf(collapsed));
        response.put("total", Integer.valueOf(store.size()));
        if (includeState) {
            // 与 POST /api/sync 的响应同形：页面拿它当「合并后的权威全量」直接落地
            response.put("records", store.allRecords());
        }
        return json(200, response);
    }

    /**
     * 导出主机里的全量记录（含墓碑），形状与 GET /api/state 的响应体一致。
     *
     * 调用方必须已持有 {@link #stateLock}。
     *
     * @return 200 {@code {ok, format, version, time, records, total}}
     */
    private Res doExport() {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("ok", Boolean.TRUE);
        body.put("format", SyncRecords.FORMAT);
        body.put("version", Long.valueOf(SyncRecords.VERSION));
        body.put("time", Long.valueOf(System.currentTimeMillis()));
        body.put("records", store.allRecords());
        body.put("total", Integer.valueOf(store.size()));
        return json(200, body);
    }

    /**
     * 这个路径 + 方法是不是「不需要令牌的组路由」。
     *
     * @param req   请求
     * @param isApi 是不是 /api/ 下的路径
     * @return true = 不用令牌也能走（配对码/建组这类引导路径）
     */
    private boolean isOpenGroupRoute(Req req, boolean isApi) {
        if (!isApi) return false;
        String path = req.path;
        if ("/api/group".equals(path) && "GET".equals(req.method)) return true;
        if ("/api/group/join".equals(path)) return true;
        if ("/api/group/create".equals(path) && !group.exists()) {
            // 严格模式下只放行本机回环（手机自己 / adb forward），局域网设备必须带主口令
            return !strictAuth() || req.peerLoopback;
        }
        return false;
    }

    /**
     * 是不是严格模式：监听在非回环地址（手机上就是 0.0.0.0）。
     *
     * @return true = 业务端点一律要令牌
     */
    private boolean strictAuth() {
        String bind = bindAddress == null ? "" : bindAddress.trim().toLowerCase(Locale.ROOT);
        if (bind.isEmpty() || "0.0.0.0".equals(bind) || "::".equals(bind) || "*".equals(bind)) return true;
        return !LOOPBACK_BIND.contains(bind);
    }

    // ── 各端点 ─────────────────────────────────────────────────────────────

    /**
     * GET / ：协议身份与端点清单（与电脑版逐字段一致）。
     *
     * @return JSON 文本
     */
    private String rootJson() {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("format", SyncRecords.FORMAT);
        body.put("version", Long.valueOf(SyncRecords.VERSION));
        body.put("tokenRequired", Boolean.valueOf(!masterToken.isEmpty()));
        body.put("tls", Boolean.TRUE);
        body.put("certFingerprint", cert == null ? null : cert.fingerprint);
        body.put("tlsFingerprint", cert == null ? null : cert.fingerprint);
        List<Object> endpoints = new ArrayList<Object>();
        endpoints.add("GET /api/health");
        endpoints.add("GET /api/state");
        endpoints.add("POST /api/sync");
        endpoints.add("GET /api/group");
        endpoints.add("POST /api/group/create");
        endpoints.add("POST /api/group/join");
        endpoints.add("POST /api/group/invite");
        endpoints.add("POST /api/group/host");
        endpoints.add("POST /api/group/revoke");
        body.put("endpoints", endpoints);
        return Json.write(body);
    }

    /**
     * /api/health 的响应体（与电脑版逐字段同名同义）。
     *
     * 只有协议身份、时间、是否要口令、证书指纹与计数：主机名、数据文件绝对路径、会话内容
     * 一律不对外。certFingerprint 与配对串里的 f= 同值同格式（64 位小写十六进制）。
     *
     * @return JSON 文本
     */
    private String healthJson() {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("ok", Boolean.TRUE);
        body.put("format", SyncRecords.FORMAT);
        body.put("version", Long.valueOf(SyncRecords.VERSION));
        body.put("time", Long.valueOf(System.currentTimeMillis()));
        body.put("tokenRequired", Boolean.valueOf(!masterToken.isEmpty()));
        body.put("tls", Boolean.TRUE);
        body.put("certFingerprint", cert == null ? null : cert.fingerprint);
        body.put("tlsFingerprint", cert == null ? null : cert.fingerprint);
        Map<String, Object> publicGroup = group.publicGroup();
        body.put("groupId", publicGroup == null ? null : Json.string(publicGroup, "groupId"));
        body.put("groupName", publicGroup == null ? null : Json.string(publicGroup, "groupName"));
        body.put("hostDeviceId", publicGroup == null ? null : Json.string(publicGroup, "hostDeviceId"));
        body.put("groupEpoch", publicGroup == null ? null : Json.integer(publicGroup, "epoch"));
        body.put("groupDevices", Integer.valueOf(publicGroup == null ? 0 : group.deviceCount()));
        for (Map.Entry<String, Object> entry : store.stats().entrySet()) {
            body.put(entry.getKey(), entry.getValue());
        }
        return Json.write(body);
    }

    /**
     * POST /api/group/create：建组（只在还没有组时可用）。
     *
     * @param req  请求
     * @param auth 鉴权结果（可能为 null）
     * @return 响应
     */
    private Res handleCreate(Req req, HostGroup.Auth auth) {
        if (group.exists()) {
            return new Res(409, jsonErrorText("组已存在，请改用加入组"));
        }
        Map<String, Object> body = Json.parseObject(req.bodyText());
        String device = trimToEmpty(Json.string(body, "device"));
        if (device.isEmpty()) {
            return new Res(400, jsonErrorText("缺少 device"));
        }
        Boolean canHostFlag = Json.bool(body, "canHost");
        boolean canHost = canHostFlag == null || canHostFlag.booleanValue();
        return doCreate(device, trimToEmpty(Json.string(body, "name")),
                trimToEmpty(Json.string(body, "groupName")), canHost);
    }

    /**
     * 建组的共同实现：HTTP 端点与本机界面都走这里，两边响应体因此必然同形。
     *
     * 调用方必须已持有 {@link #stateLock}（dispatch 与本机界面都是这么做的）。
     *
     * @param device    建组设备 id（非空，调用方已校验）
     * @param name      设备显示名（可空）
     * @param groupName 组名（可空）
     * @param canHost   这台设备能不能当主机
     * @return 200 响应（body 即界面要的 JSON）
     */
    private Res doCreate(String device, String name, String groupName, boolean canHost) {
        long now = System.currentTimeMillis();
        HostGroup.CreateOutcome outcome = group.create(device, name, groupName, canHost, now);
        log("建组 " + group.groupId() + "（主机设备 " + device + "）");
        Map<String, Object> response = new LinkedHashMap<String, Object>();
        response.put("ok", Boolean.TRUE);
        response.put("group", group.publicGroup());
        response.put("deviceToken", outcome.token);
        Map<String, Object> invite = new LinkedHashMap<String, Object>();
        invite.put("code", outcome.code);
        invite.put("expiresAt", Long.valueOf(outcome.expiresAt));
        response.put("invite", invite);
        response.put("certFingerprint", cert == null ? null : cert.fingerprint);
        response.put("pair", PairTarget.pairPayload(outcome.code, outcome.expiresAt, bindAddress, port,
                publicHost, cert == null ? null : cert.fingerprint));
        return json(200, response);
    }

    /**
     * POST /api/group/join：用一次性配对码加入。
     *
     * @param req  请求
     * @param auth 鉴权结果（可能为 null；加入本来就还没令牌）
     * @return 响应
     */
    private Res handleJoin(Req req, HostGroup.Auth auth) {
        if (!group.exists()) {
            return new Res(404, jsonErrorText("还没有组，请先在主机上创建组"));
        }
        Map<String, Object> body = Json.parseObject(req.bodyText());
        String code = Json.string(body, "code");
        code = code == null ? "" : code.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
        String device = trimToEmpty(Json.string(body, "device"));
        if (code.isEmpty() || device.isEmpty()) {
            return new Res(400, jsonErrorText("缺少配对码或 device"));
        }
        String name = trimToEmpty(Json.string(body, "name"));
        Boolean canHostFlag = Json.bool(body, "canHost");
        boolean canHost = canHostFlag != null && canHostFlag.booleanValue();
        HostGroup.JoinOutcome outcome = group.join(code, device, name, canHost, System.currentTimeMillis());
        switch (outcome.status) {
            case NO_GROUP:
                return new Res(404, jsonErrorText("还没有组，请先在主机上创建组"));
            case BAD_REQUEST:
                return new Res(400, jsonErrorText("缺少配对码或 device"));
            case BAD_CODE:
                return new Res(403, jsonErrorText("配对码无效或已过期"));
            default:
                break;
        }
        log("设备加入 " + device + "（组 " + group.groupId() + "，共 " + group.deviceCount() + " 台）");
        Map<String, Object> response = new LinkedHashMap<String, Object>();
        response.put("ok", Boolean.TRUE);
        response.put("group", group.publicGroup());
        response.put("deviceToken", outcome.token);
        return json(200, response);
    }

    /**
     * POST /api/group/invite：生成一次性配对码（仅主机或主口令）。
     *
     * @param req  请求
     * @param auth 鉴权结果
     * @return 响应
     */
    private Res handleInvite(Req req, HostGroup.Auth auth) {
        if (!group.exists()) {
            return new Res(404, jsonErrorText("还没有组"));
        }
        if (!isHost(auth)) {
            return new Res(403, jsonErrorText("只有主机能生成配对码"));
        }
        return doInvite();
    }

    /**
     * 生成配对码的共同实现（HTTP 端点与本机界面共用；调用方已判过权限）。
     *
     * @return 200 响应，body 里有 invite / certFingerprint / pair
     */
    private Res doInvite() {
        Map<String, Object> invite = group.newInvite(System.currentTimeMillis());
        String code = Json.string(invite, "code");
        long expiresAt = Json.integer(invite, "expiresAt").longValue();
        log("生成配对码（10 分钟有效）");
        Map<String, Object> response = new LinkedHashMap<String, Object>();
        response.put("ok", Boolean.TRUE);
        response.put("invite", invite);
        response.put("certFingerprint", cert == null ? null : cert.fingerprint);
        response.put("pair", PairTarget.pairPayload(code, expiresAt, bindAddress, port, publicHost,
                cert == null ? null : cert.fingerprint));
        return json(200, response);
    }

    /**
     * POST /api/group/host：换主机（epoch 必须与当前一致）。
     *
     * @param req  请求
     * @param auth 鉴权结果
     * @return 响应
     */
    private Res handleHost(Req req, HostGroup.Auth auth) {
        if (!group.exists()) {
            return new Res(404, jsonErrorText("还没有组"));
        }
        Map<String, Object> body = Json.parseObject(req.bodyText());
        String targetId = trimToEmpty(Json.string(body, "targetDeviceId"));
        Long requestEpoch = Json.integer(body, "epoch");
        Map<String, Object> publicGroup = group.publicGroup();
        Map<String, Object> devices = null;
        if (publicGroup != null) {
            Object list = publicGroup.get("devices");
            devices = null;
            if (list instanceof List) {
                for (Object item : (List<?>) list) {
                    Map<String, Object> device = Json.asObject(item);
                    if (device != null && targetId.equals(Json.string(device, "id"))) {
                        devices = device;
                    }
                }
            }
        }
        if (targetId.isEmpty() || devices == null) {
            return new Res(404, jsonErrorText("目标设备不在组里"));
        }
        if (requestEpoch == null || requestEpoch.intValue() != group.epoch()) {
            Map<String, Object> response = new LinkedHashMap<String, Object>();
            response.put("ok", Boolean.FALSE);
            response.put("error", "epoch_stale");
            response.put("group", publicGroup);
            return json(409, response);
        }
        Boolean canHost = Json.bool(devices, "canHost");
        if (canHost == null || !canHost.booleanValue()) {
            return new Res(409, jsonErrorText("目标设备不能当主机"));
        }
        HostGroup.HostStatus status = group.changeHost(targetId, requestEpoch.longValue());
        if (status == HostGroup.HostStatus.EPOCH_STALE) {
            Map<String, Object> response = new LinkedHashMap<String, Object>();
            response.put("ok", Boolean.FALSE);
            response.put("error", "epoch_stale");
            response.put("group", group.publicGroup());
            return json(409, response);
        }
        if (status != HostGroup.HostStatus.OK) {
            return new Res(404, jsonErrorText("目标设备不在组里"));
        }
        log("主机变更为 " + targetId + "（epoch " + group.epoch() + "）");
        Map<String, Object> response = new LinkedHashMap<String, Object>();
        response.put("ok", Boolean.TRUE);
        response.put("group", group.publicGroup());
        return json(200, response);
    }

    /**
     * POST /api/group/revoke：移除设备（仅主机或主口令）。
     *
     * @param req  请求
     * @param auth 鉴权结果
     * @return 响应
     */
    private Res handleRevoke(Req req, HostGroup.Auth auth) {
        if (!group.exists()) {
            return new Res(404, jsonErrorText("还没有组"));
        }
        if (!isHost(auth)) {
            return new Res(403, jsonErrorText("只有主机能移除设备"));
        }
        Map<String, Object> body = Json.parseObject(req.bodyText());
        return doRevoke(trimToEmpty(Json.string(body, "targetDeviceId")));
    }

    /**
     * 移除设备的共同实现（HTTP 端点与本机界面共用；调用方已判过权限）。
     *
     * @param targetId 目标设备 id
     * @return 200 / 404「目标设备不在组里」/ 409「不能移除主机自己」
     */
    private Res doRevoke(String targetId) {
        boolean known = false;
        Map<String, Object> publicGroup = group.publicGroup();
        if (publicGroup != null && publicGroup.get("devices") instanceof List) {
            for (Object item : (List<?>) publicGroup.get("devices")) {
                Map<String, Object> device = Json.asObject(item);
                if (device != null && targetId.equals(Json.string(device, "id"))) known = true;
            }
        }
        if (targetId.isEmpty() || !known) {
            return new Res(404, jsonErrorText("目标设备不在组里"));
        }
        if (targetId.equals(group.hostDeviceId())) {
            return new Res(409, jsonErrorText("不能移除主机自己，请先更换主机"));
        }
        group.revoke(targetId);
        log("移除设备 " + targetId);
        Map<String, Object> response = new LinkedHashMap<String, Object>();
        response.put("ok", Boolean.TRUE);
        response.put("group", group.publicGroup());
        return json(200, response);
    }

    /**
     * POST /api/sync：把推上来的记录按 LWW 合并，回合并后的全量。
     *
     * @param req  请求
     * @param auth 鉴权结果
     * @return 响应
     */
    private Res handleSync(Req req, HostGroup.Auth auth) {
        Map<String, Object> payload;
        try {
            payload = Json.asObject(Json.parse(req.bodyText()));
        } catch (Json.ParseException bad) {
            return new Res(400, jsonErrorText("请求体不是合法 JSON：" + bad.getMessage()));
        }
        if (payload == null) {
            // 电脑版在 payload 不是对象时各条判断自然落空，最后报「records 必须是数组」
            payload = new LinkedHashMap<String, Object>();
        }
        if (payload.containsKey("format") && !SyncRecords.FORMAT.equals(payload.get("format"))) {
            return new Res(400, jsonErrorText("同步协议不匹配"));
        }
        Long pushedEpoch = Json.integer(payload, "epoch");
        if (group.exists() && pushedEpoch != null && pushedEpoch.longValue() < group.epoch()) {
            Map<String, Object> response = new LinkedHashMap<String, Object>();
            response.put("ok", Boolean.FALSE);
            response.put("error", "epoch_stale");
            response.put("group", group.publicGroup());
            return json(409, response);
        }
        if (auth != null && auth.device != null) {
            String device = Json.string(payload, "device");
            if (!auth.device.id.equals(device)) {
                return new Res(403, jsonErrorText("device 与设备令牌不一致"));
            }
        }
        List<Object> incomingRaw = Json.asArray(payload.get("records"));
        if (incomingRaw == null) {
            return new Res(400, jsonErrorText("records 必须是数组"));
        }
        List<Map<String, Object>> incoming = new ArrayList<Map<String, Object>>(incomingRaw.size());
        for (int i = 0; i < incomingRaw.size(); i++) {
            Map<String, Object> record = SyncRecords.normalize(incomingRaw.get(i));
            if (record == null) {
                return new Res(400, jsonErrorText("records[" + i + "] 不是合法记录"));
            }
            incoming.add(record);
        }
        int[] applied = store.push(incoming);
        int collapsed = store.collapseDeletedSessions();
        Map<String, Object> response = new LinkedHashMap<String, Object>();
        response.put("ok", Boolean.TRUE);
        response.put("format", SyncRecords.FORMAT);
        response.put("version", Long.valueOf(SyncRecords.VERSION));
        response.put("time", Long.valueOf(System.currentTimeMillis()));
        Map<String, Object> appliedMap = new LinkedHashMap<String, Object>();
        appliedMap.put("accepted", Integer.valueOf(applied[0]));
        appliedMap.put("rejected", Integer.valueOf(applied[1]));
        response.put("applied", appliedMap);
        response.put("collapsed", Integer.valueOf(collapsed));
        response.put("records", store.allRecords());
        return json(200, response);
    }

    /**
     * 请求方是不是主机（主口令算管理员；设备令牌比设备 id）。
     *
     * @param auth 鉴权结果（可能为 null）
     * @return true = 是主机/管理员
     */
    private boolean isHost(HostGroup.Auth auth) {
        if (auth == null) return false;
        if (auth.legacy) return true;
        return auth.device != null && auth.device.id.equals(group.hostDeviceId());
    }

    // ── 本机界面（阶段 3 设置页）─────────────────────────────────────────────
    //
    // 手机是这台主机的「本机」：能点到设置页的人本来就拿着设备，所以界面上的建组 / 生成配对码 /
    // 移除设备不走 HTTPS、也不要设备令牌（等价于电脑版拿主口令直连自己的回环地址）。
    // 安全边界因此落在「本机界面」这一层，而不是网络上。
    //
    // 成功响应体与对应 HTTP 端点**同一个实现**（doCreate / doInvite / doRevoke），
    // 界面才能照抄电脑版的渲染逻辑（尤其是 pair 里那张二维码）；
    // 失败时多一个 code 字段，界面拿它做 i18n 映射，不靠猜中文文案。

    /** 主机没启动时本机界面的失败文案（{@link HostRuntime} 也用这一份）。 */
    public static final String MSG_NOT_RUNNING = "主机未运行";

    /**
     * 组信息（对外视图，与 GET /api/group 的 group 同形）。
     *
     * @return JSON：{ok:true, group:{…}|null} 或 {ok:false, code, error}
     */
    public String localGroupJson() {
        synchronized (stateLock) {
            if (group == null) return localError("not_running", MSG_NOT_RUNNING);
            Map<String, Object> body = new LinkedHashMap<String, Object>();
            body.put("ok", Boolean.TRUE);
            body.put("group", group.publicGroup());
            return Json.write(body);
        }
    }

    /**
     * 建组（本机作为第一台设备，canHost 固定 true）。
     *
     * @param deviceId   本机设备 id（界面传设置里那份，保证与客户端身份一致）
     * @param deviceName 设备显示名（可空）
     * @param groupName  组名（可空）
     * @return JSON：成功 = 与 POST /api/group/create 同形的响应体；失败带 code
     */
    public String localCreateJson(String deviceId, String deviceName, String groupName) {
        synchronized (stateLock) {
            if (group == null) return localError("not_running", MSG_NOT_RUNNING);
            if (group.exists()) return localError("group_exists", "组已存在，请改用加入组");
            String device = trimToEmpty(deviceId);
            if (device.isEmpty()) return localError("missing_device", "缺少 device");
            return doCreate(device, trimToEmpty(deviceName), trimToEmpty(groupName), true).body;
        }
    }

    /**
     * 生成一次性配对码（10 分钟有效）。
     *
     * @return JSON：成功 = 与 POST /api/group/invite 同形的响应体；失败带 code
     */
    public String localInviteJson() {
        synchronized (stateLock) {
            if (group == null) return localError("not_running", MSG_NOT_RUNNING);
            if (!group.exists()) return localError("no_group", "还没有组");
            return doInvite().body;
        }
    }

    /**
     * 移除设备（主机自己不能移除）。
     *
     * @param deviceId 目标设备 id
     * @return JSON：成功 = 与 POST /api/group/revoke 同形的响应体；失败带 code
     */
    public String localRevokeJson(String deviceId) {
        synchronized (stateLock) {
            if (group == null) return localError("not_running", MSG_NOT_RUNNING);
            if (!group.exists()) return localError("no_group", "还没有组");
            Res res = doRevoke(trimToEmpty(deviceId));
            if (res.status == 200) return res.body;
            if (res.status == 409) return localError("host_self", "不能移除主机自己，请先更换主机");
            return localError("unknown_device", "目标设备不在组里");
        }
    }

    // ── 本机页面 ↔ 主机（阶段 4 方案 B：原生直接读写 SyncStore）──────────────
    //
    // 为什么不做「页面当自己主机的客户端」（方案 A′）：那要把设备令牌送进 JS、
    // 还会把证书 pin 钉成自己那张（于是本机不能再连电脑 7788）。
    // 方案 B 只多两个显式动作：页面把自己 IndexedDB 的记录交进来（import），
    // 再把主机里的全量取回去（export）—— 不碰令牌、不碰 TLS，失败模式清楚。
    //
    // 两个方法与 HTTP 端点 /api/host/* 共用同一个实现（doImport / doExport），
    // 因此「桥走通」与「curl 走通」必然是同一套语义（与 doCreate/localCreateJson 同理）。

    /**
     * 本机页面把自己的记录推进主机（逐条 LWW 合并）。
     *
     * @param payload JSON：{@code {"records":[…]}} 或直接一个记录数组
     * @return JSON：成功 = 与 POST /api/host/import 同形的响应体；失败带 code
     */
    public String localImportJson(String payload) {
        synchronized (stateLock) {
            if (store == null) return localError("not_running", MSG_NOT_RUNNING);
            Res res = doImport(payload == null ? "" : payload);
            if (res.status == 200) return res.body;
            // 页面侧校验过形状才发过来，走到这里说明是调用方的编程错误或手改的请求体：
            // 把 HTTP 那句原文（含 records[i] 的下标）原样带回，别折成一句「失败」
            String detail = localErrorMessage(res.body);
            return localError(res.status == 400 ? "bad_request" : "internal", detail);
        }
    }

    /**
     * 把主机里的全量记录导给本机页面。
     *
     * @return JSON：成功 = 与 GET /api/host/export（以及 GET /api/state）同形的响应体；失败带 code
     */
    public String localExportJson() {
        synchronized (stateLock) {
            if (store == null) return localError("not_running", MSG_NOT_RUNNING);
            return doExport().body;
        }
    }

    /**
     * 从错误响应体里取回 error 原文（拿不到就给一句通用文案）。
     *
     * @param body 响应体 JSON
     * @return 错误原文
     */
    private static String localErrorMessage(String body) {
        String message = Json.string(Json.parseObject(body), "error");
        return message == null || message.isEmpty() ? "导入失败" : message;
    }

    /**
     * 本机界面的失败响应（多带一个 code，界面据此选文案）。
     *
     * @param code    机器可读错误码（not_running / group_exists / no_group / missing_device / unknown_device / host_self）
     * @param message 中文文案（与 HTTP 端点同一句，界面在 code 不认识时直接显示它）
     * @return JSON 文本
     */
    private static String localError(String code, String message) {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("ok", Boolean.FALSE);
        body.put("code", code);
        body.put("error", message);
        return Json.write(body);
    }

    // ── 请求解析 ───────────────────────────────────────────────────────────

    /**
     * 解析请求行与请求头。
     *
     * @param req  解析结果写在这里
     * @param text 请求头文本（ISO-8859-1 解，协议规定是字节兼容的）
     * @return true = 解析成功
     */
    private static boolean parseHead(Req req, String text) {
        String[] lines = text.split("\r\n|\n");
        if (lines.length == 0) return false;
        String[] parts = lines[0].trim().split(" ");
        if (parts.length < 2) return false;
        req.method = parts[0].toUpperCase(Locale.ROOT);
        String target = parts[1];
        int query = target.indexOf('?');
        req.path = query >= 0 ? target.substring(0, query) : target;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) break;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            req.headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    line.substring(colon + 1).trim());
        }
        return true;
    }

    /**
     * 从请求头里取令牌：Authorization: Bearer … 或 X-Sync-Token。
     *
     * @param req 请求
     * @return 令牌明文；没带为空串
     */
    private static String presentedToken(Req req) {
        String auth = req.header("authorization");
        if (auth != null) {
            Matcher matcher = BEARER.matcher(auth.trim());
            if (matcher.matches()) return matcher.group(1).trim();
        }
        String header = req.header("x-sync-token");
        return header == null ? "" : header.trim();
    }

    /**
     * 请求来源是否放行（与电脑版同一套判据，只是这里不接 --allow-origin 追加源）。
     *
     * @param origin     请求头 Origin
     * @param hostHeader 请求头 Host（同源基准）
     * @return true = 放行（含没有 Origin 的 curl / 同源导航）
     */
    private static boolean originAllowed(String origin, String hostHeader) {
        if (origin == null || origin.trim().isEmpty()) return true;
        String value = origin.trim().toLowerCase(Locale.ROOT);
        if (WEBVIEW_ORIGIN.equals(value)) return true;
        String host = hostHeader == null ? "" : hostHeader.trim().toLowerCase(Locale.ROOT);
        if (!host.isEmpty() && ("http://" + host).equals(value)) return true;
        if (!host.isEmpty() && ("https://" + host).equals(value)) return true;
        // 回环任意端口（本机 dev server / 本地 Web 服务）：只认 http + 回环主机
        String scheme = value.contains("://") ? value.substring(0, value.indexOf("://")) : "";
        String originHost = originHost(value);
        return "http".equals(scheme) && originHost != null && LOOPBACK_ORIGIN_HOSTS.contains(originHost);
    }

    /**
     * 从 origin 字符串里取出主机名（剥掉 userinfo 与端口；保留 IPv6 的方括号）。
     *
     * @param origin 已小写化的 origin
     * @return 主机名；解析不出来 null
     * @remarks 用「剥 userinfo」而不是拼字符串：挡住 http://127.0.0.1:80@evil.example 这类混淆写法
     */
    private static String originHost(String origin) {
        int scheme = origin.indexOf("://");
        if (scheme < 0) return null;
        String rest = origin.substring(scheme + 3);
        int end = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        rest = rest.substring(0, end);
        int at = rest.lastIndexOf('@');
        if (at >= 0) rest = rest.substring(at + 1);
        if (rest.startsWith("[")) {
            int close = rest.indexOf(']');
            return close > 0 ? rest.substring(0, close + 1) : rest;
        }
        int colon = rest.lastIndexOf(':');
        return colon >= 0 ? rest.substring(0, colon) : rest;
    }

    /**
     * 读请求头：读到空行为止，最多 {@link #MAX_HEAD_BYTES} 字节。
     *
     * @param in 连接输入流
     * @return 读到的字节（可能包含请求体的开头）；连接直接关闭时返回已读部分
     * @throws IOException 读失败
     */
    private static byte[] readHead(InputStream in) throws IOException {
        ByteArrayOutputStream acc = new ByteArrayOutputStream(1024);
        byte[] buffer = new byte[1024];
        while (acc.size() <= MAX_HEAD_BYTES) {
            int n = in.read(buffer);
            if (n < 0) return acc.toByteArray();
            acc.write(buffer, 0, n);
            byte[] bytes = acc.toByteArray();
            if (findHeadEnd(bytes) >= 0) return bytes;
        }
        return acc.toByteArray();
    }

    /**
     * 请求头结束的位置（空行之后的下标）。
     *
     * @param bytes 已读字节
     * @return 下标；还没读完 -1
     */
    private static int findHeadEnd(byte[] bytes) {
        for (int i = 0; i < bytes.length - 1; i++) {
            if (bytes[i] == '\n' && bytes[i + 1] == '\n') return i + 2;
            if (bytes[i] == '\r' && bytes[i + 1] == '\n' && i + 3 < bytes.length
                    && bytes[i + 2] == '\r' && bytes[i + 3] == '\n') {
                return i + 4;
            }
        }
        return -1;
    }

    /**
     * 读请求体：已读到的尾部 + 继续读，直到凑满 Content-Length。
     *
     * @param in        连接输入流
     * @param headBytes 已读字节（可能含 body 开头）
     * @param headEnd   请求头结束位置
     * @param length    Content-Length
     * @return 请求体（长度 = length）
     * @throws IOException 读失败（客户端断开）
     */
    private static byte[] readBody(InputStream in, byte[] headBytes, int headEnd, int length) throws IOException {
        byte[] body = new byte[length];
        int already = Math.max(0, headBytes.length - headEnd);
        int copied = Math.min(already, length);
        if (copied > 0) System.arraycopy(headBytes, headEnd, body, 0, copied);
        int offset = copied;
        byte[] buffer = new byte[8192];
        while (offset < length) {
            int n = in.read(buffer, 0, Math.min(buffer.length, length - offset));
            if (n < 0) throw new IOException("请求体没读完（已读 " + offset + " / " + length + "）");
            System.arraycopy(buffer, 0, body, offset, n);
            offset += n;
        }
        return body;
    }

    // ── 响应 ───────────────────────────────────────────────────────────────

    /**
     * 写一个完整响应（Connection: close）。
     *
     * @param socket   连接
     * @param res      响应
     * @param headOnly HEAD 请求：只发头，不发体
     * @throws IOException 写失败
     */
    private static void write(SSLSocket socket, Res res, boolean headOnly) throws IOException {
        byte[] payload = res.body == null ? new byte[0] : res.body.getBytes(StandardCharsets.UTF_8);
        StringBuilder head = new StringBuilder(256);
        head.append("HTTP/1.1 ").append(res.status).append(' ').append(reason(res.status)).append("\r\n");
        if (res.status != 204) {
            head.append("Content-Type: application/json; charset=utf-8\r\n");
            head.append("Content-Length: ").append(payload.length).append("\r\n");
            head.append("Cache-Control: no-store\r\n");
        }
        head.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n");
        head.append("Access-Control-Allow-Headers: Content-Type, Authorization, X-Sync-Token\r\n");
        head.append("Access-Control-Max-Age: 600\r\n");
        head.append("Vary: Origin\r\n");
        if (res.originAllowed && res.origin != null && !res.origin.trim().isEmpty()) {
            head.append("Access-Control-Allow-Origin: ").append(res.origin).append("\r\n");
        }
        head.append("X-Content-Type-Options: nosniff\r\n");
        head.append("Connection: close\r\n\r\n");
        OutputStream out = socket.getOutputStream();
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!headOnly && res.status != 204 && payload.length > 0) out.write(payload);
        out.flush();
    }

    /**
     * 状态码 → 原因短语。
     *
     * @param status 状态码
     * @return 短语
     */
    private static String reason(int status) {
        switch (status) {
            case 200:
                return "OK";
            case 204:
                return "No Content";
            case 400:
                return "Bad Request";
            case 401:
                return "Unauthorized";
            case 403:
                return "Forbidden";
            case 404:
                return "Not Found";
            case 409:
                return "Conflict";
            case 411:
                return "Length Required";
            case 413:
                return "Payload Too Large";
            case 500:
                return "Internal Server Error";
            default:
                return "OK";
        }
    }

    /**
     * 把响应挂上 Origin（CORS 回显要用）。
     *
     * @param res    响应
     * @param origin 请求头 Origin
     * @return 同一个响应
     */
    private static Res withOrigin(Res res, String origin) {
        res.origin = origin;
        return res;
    }

    /**
     * 组装 JSON 响应。
     *
     * @param status 状态码
     * @param body   响应体（JSON 值）
     * @return 响应
     */
    private static Res json(int status, Object body) {
        return new Res(status, Json.write(body));
    }

    /**
     * 机器可读错误码的响应体（内部用）。
     *
     * @param code 错误码
     * @return JSON 文本
     */
    private static String jsonError(String code) {
        return "{\"ok\":false,\"error\":\"" + code + "\"}";
    }

    /**
     * 人话错误文案的响应体（与电脑版逐字一致）。
     *
     * @param message 文案
     * @return JSON 文本
     */
    private static String jsonErrorText(String message) {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("ok", Boolean.FALSE);
        body.put("error", message);
        return Json.write(body);
    }

    // ── 小工具 ─────────────────────────────────────────────────────────────

    /**
     * 地址是不是回环（用于判定「这是手机自己连自己」）。
     *
     * @param address 对端地址
     * @return true = 回环
     */
    private static boolean isLoopback(InetAddress address) {
        return address != null && address.isLoopbackAddress();
    }

    /**
     * 去空白；null 视为空串。
     *
     * @param value 原文
     * @return 去空白后的文本
     */
    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * 把异常折成一句人话（端口占用单独给一句，这是最常见的失败）。
     *
     * @param failure 异常
     * @return 可显示的错误文本
     */
    private String describe(Exception failure) {
        if (failure instanceof BindException) {
            return "端口 " + port + " 已被占用";
        }
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    /**
     * 记一行日志（没有接日志时什么也不做）。
     *
     * @param message 文本
     */
    private void log(String message) {
        Log sink = logger;
        if (sink != null) sink.line(message);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(SSLSocket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
            // 关不掉就算了，进程退出时系统会回收
        }
    }

    /**
     * 状态快照。字段都是「能直接写进 JSON / 直接显示」的形态，MainActivity 与桌面工具共用。
     *
     * 注意：这里比 /api/health 多（端口、路径、错误、绑定地址）——那些是给**本机界面**看的，
     * 协议里不回（电脑版同样不对外泄漏主机名与数据文件路径）。
     */
    public static final class Status {

        /** 是否正在监听。 */
        public boolean running;

        /** 服务标识，恒为 {@link HostServer#SERVICE}。 */
        public String service = SERVICE;

        /** 应用侧版本号（不是协议版本）。 */
        public String version = VERSION;

        /** 监听端口。 */
        public int port;

        /** 监听地址。 */
        public String bindAddress = "";

        /** 是否严格模式（业务端点一律要令牌）。 */
        public boolean strictAuth;

        /** 是否设了主口令（协议字段 tokenRequired 的来源）。 */
        public boolean tokenRequired;

        /** 证书指纹（64 位小写十六进制）；还没生成过证书时为空串。 */
        public String certFingerprint = "";

        /** 证书 subject DN。 */
        public String certSubject = "";

        /** 证书 SAN 文本。 */
        public String certSan = "";

        /** 证书到期时间（UTC 毫秒）。 */
        public long certExpiresAt;

        /** 这份证书是不是本次刚生成的。 */
        public boolean certCreated;

        /** 组 id（没入组为空串）。 */
        public String groupId = "";

        /** 主机设备 id（没入组为空串）。 */
        public String groupHostDeviceId = "";

        /** 组成员数。 */
        public int groupDevices;

        /** 组 epoch（没入组为 0）。 */
        public int groupEpoch;

        /** 记录条数。 */
        public int records;

        /** 数据文件路径（只给本机界面看）。 */
        public String dataFile = "";

        /** 组文件路径（只给本机界面看）。 */
        public String groupFile = "";

        /** 启动时间（UTC 毫秒）；没启动过为 0。 */
        public long startedAt;

        /** 已处理请求数。 */
        public long requests;

        /** 最近一次错误（空串 = 没有错误）。 */
        public String error = "";

        /**
         * 状态 → JSON。给 WebView 的 JS 桥和 adb/logcat 看。
         *
         * @return 单行 JSON
         */
        public String toJson() {
            StringBuilder sb = new StringBuilder(512);
            sb.append("{\"running\":").append(running);
            sb.append(",\"service\":\"").append(escape(service)).append('"');
            sb.append(",\"version\":\"").append(escape(version)).append('"');
            sb.append(",\"port\":").append(port);
            sb.append(",\"bindAddress\":\"").append(escape(bindAddress)).append('"');
            sb.append(",\"strictAuth\":").append(strictAuth);
            sb.append(",\"tokenRequired\":").append(tokenRequired);
            sb.append(",\"certFingerprint\":\"").append(escape(certFingerprint)).append('"');
            sb.append(",\"certSubject\":\"").append(escape(certSubject)).append('"');
            sb.append(",\"certSan\":\"").append(escape(certSan)).append('"');
            sb.append(",\"certExpiresAt\":").append(certExpiresAt);
            sb.append(",\"certCreated\":").append(certCreated);
            sb.append(",\"groupId\":\"").append(escape(groupId)).append('"');
            sb.append(",\"groupHostDeviceId\":\"").append(escape(groupHostDeviceId)).append('"');
            sb.append(",\"groupDevices\":").append(groupDevices);
            sb.append(",\"groupEpoch\":").append(groupEpoch);
            sb.append(",\"records\":").append(records);
            sb.append(",\"dataFile\":\"").append(escape(dataFile)).append('"');
            sb.append(",\"groupFile\":\"").append(escape(groupFile)).append('"');
            sb.append(",\"startedAt\":").append(startedAt);
            sb.append(",\"requests\":").append(requests);
            sb.append(",\"error\":\"").append(escape(error)).append('"');
            sb.append('}');
            return sb.toString();
        }

        @Override
        public String toString() {
            return toJson();
        }

        /**
         * 「从没启动过」的快照：端口与指纹取上次落盘的值，好让 UI 在开关关闭时也能显示。
         *
         * @param port        上次用的端口
         * @param fingerprint 上次生成的证书指纹（可为空）
         * @return 状态
         */
        public static Status stopped(int port, String fingerprint) {
            Status status = new Status();
            status.running = false;
            status.port = port > 0 ? port : DEFAULT_PORT;
            status.bindAddress = DEFAULT_BIND;
            status.strictAuth = true;
            status.certFingerprint = fingerprint == null ? "" : fingerprint;
            return status;
        }

        /**
         * JSON 字符串转义（只处理控制字符与引号/反斜杠；非 ASCII 一律转成反斜杠 + u + 四位十六进制）。
         *
         * @param text 原文，null 视为空串
         * @return 可直接放进双引号里的文本
         */
        static String escape(String text) {
            if (text == null) return "";
            StringBuilder sb = new StringBuilder(text.length() + 8);
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '"') {
                    sb.append("\\\"");
                } else if (c == '\\') {
                    sb.append("\\\\");
                } else if (c == '\n') {
                    sb.append("\\n");
                } else if (c == '\r') {
                    sb.append("\\r");
                } else if (c == '\t') {
                    sb.append("\\t");
                } else if (c < 0x20 || c > 0x7E) {
                    sb.append(String.format("\\u%04x", (int) c));
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
    }
}
