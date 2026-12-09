package ds.app.host;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 手机当数据主机：进程内唯一的服务实例，以及本机界面要用的组操作。
 *
 * 为什么单独一个类
 * ================
 * 阶段 1/2 里 {@link HostServer} 的实例挂在 MainActivity 上，语义是「Activity 活着主机才活着」。
 * 阶段 3 起宿主换成了前台 Service（{@code ds.app.HostService}），于是实例的所有权必须从
 * Activity 搬出来 —— Activity、Service、通知栏、JS 桥都只是「访问者」，谁先谁后都不该
 * 影响主机在不在。把实例放进本类的静态字段，就是这条新语义的落点。
 *
 * 为什么放在 host/ 而不是 ds.app/
 * ==============================
 * 本类**不依赖 Android API**（参数只收 File / int / String，日志出口是 {@link HostServer.Log}）。
 * 这一点是硬约束：{@code tools/host-sync-check.ps1} 会把 host/ 下的源码整目录丢给桌面 JDK 编译，
 * 与电脑版 sync-server 做逐字段对拍。任何一个 android.* 引用都会让对拍脚本编不过，
 * 也就等于「手机端的协议实现不再被验证」。Android 那一层（Context / SharedPreferences /
 * 通知 / WakeLock）全部放在 {@code ds.app.HostService} 与 {@code ds.app.HostPrefs} 里。
 *
 * 线程安全
 * ========
 * 所有方法都在同一把锁上串行；{@link HostServer#start()} / {@link HostServer#stop()} 本身也是幂等的，
 * 因此「Activity 与 Service 同时想启动」不会有第二个监听端口。
 */
public final class HostRuntime {

    /** 当前实例；null = 本进程还没创建过（可能从没启动，也可能已停）。 */
    private static volatile HostServer server;

    /** 建/停/换端口共用的串行锁。 */
    private static final Object LOCK = new Object();

    /** 最近一次启动失败的原因（没有实例时界面也要能显示出来）。 */
    private static volatile String lastError = "";

    private HostRuntime() {
    }

    /**
     * @return 当前实例；本进程还没创建过时为 null
     */
    public static HostServer server() {
        return server;
    }

    /**
     * 当前进程里主机是不是正在监听。
     *
     * @return true = 端口在听
     */
    public static boolean isRunning() {
        HostServer current = server;
        return current != null && current.isRunning();
    }

    /**
     * 启动（或复用）主机；端口变了会先停掉旧实例再建新的。
     *
     * 幂等：已经在这个端口上跑着就直接返回当前状态，不会重建证书、也不会闪断端口。
     * 失败不抛异常 —— 端口被占、证书文件损坏都是用户级错误，原因写进 {@code status.error}。
     *
     * @param dataDir     数据目录（证书、sync-data.json、group.json）
     * @param port        监听端口（≤0 时用 HostServer.DEFAULT_PORT）
     * @param masterToken 主口令；空串 = 不设
     * @param log         日志出口（可 null；每次调用都会重新绑定）
     * @return 启动后的状态快照
     */
    public static HostServer.Status start(File dataDir, int port, String masterToken, HostServer.Log log) {
        return start(dataDir, port, masterToken, "", log);
    }

    /**
     * 同上，额外带上「本机内部口令」（阶段 4 的 /api/host/* 用它，只认回环来源）。
     *
     * @param dataDir     数据目录（证书、sync-data.json、group.json）
     * @param port        监听端口（≤0 时用 HostServer.DEFAULT_PORT）
     * @param masterToken 主口令；空串 = 不设
     * @param localToken  本机内部口令；空串 = 关掉 /api/host/*（桌面工具用空串即可）
     * @param log         日志出口（可 null；每次调用都会重新绑定）
     * @return 启动后的状态快照
     */
    public static HostServer.Status start(File dataDir, int port, String masterToken, String localToken,
            HostServer.Log log) {
        synchronized (LOCK) {
            try {
                HostServer current = server;
                if (current == null || current.port() != port) {
                    if (current != null) current.stop();
                    current = new HostServer(dataDir, port);
                    server = current;
                }
                current.setMasterToken(masterToken);
                current.setLocalToken(localToken);
                if (log != null) current.setLogger(log);
                HostServer.Status status = current.start();
                lastError = status.error == null ? "" : status.error;
                return status;
            } catch (Throwable failure) {
                // 证书生成 / KeyStore / JSSE 任何一环挂了，都折成「没起来 + 原因」
                lastError = String.valueOf(failure);
                HostServer.Status status = HostServer.Status.stopped(port, "");
                status.error = lastError;
                return status;
            }
        }
    }

    /**
     * 停止（幂等，不抛异常）。
     *
     * @return 停完之后的快照；本进程没有实例时为 null（调用方自己用落盘值拼状态）
     */
    public static HostServer.Status stop() {
        synchronized (LOCK) {
            HostServer current = server;
            if (current == null) return null;
            if (current.isRunning()) current.stop();
            return current.snapshot();
        }
    }

    /**
     * 只读状态；不会创建实例。
     *
     * @return 实例快照；没有实例时 null
     */
    public static HostServer.Status snapshot() {
        HostServer current = server;
        return current == null ? null : current.snapshot();
    }

    /** @return 最近一次启动失败的原因（空串 = 没有） */
    public static String lastError() {
        return lastError;
    }

    /**
     * 设置主口令。运行中调用同样有效 —— 每个请求都从 HostServer 的字段现读（见 HostServer#setMasterToken）。
     *
     * @param token 口令明文（空串 = 清除）
     */
    public static void setMasterToken(String token) {
        HostServer current = server;
        if (current != null) current.setMasterToken(token);
    }

    // ── 本机界面的组操作 ──────────────────────────────────────────────────────
    //
    // 手机是这台主机的「本机」，所以界面上的建组 / 生成配对码 / 移除设备不需要走 HTTPS，
    // 也不需要设备令牌：能点到这个界面的人本来就有设备。安全边界因此落在「本机界面」上，
    // 与电脑版用 --token 或回环地址访问自己是同一个假设。
    //
    // 返回的 JSON 与对应 HTTP 端点的响应体同形（建组/配对码连 pair 都一致，界面才能直接
    // 把同一张二维码画出来），只在失败时多一个 code 字段给界面做 i18n 映射。

    /**
     * 组信息（对外视图，形状与 GET /api/group 的 group 相同）。
     *
     * @return JSON：{ok:true, group:{…}|null} 或 {ok:false, code, error}
     */
    public static String groupJson() {
        HostServer current = server;
        if (current == null) return notRunning();
        return current.localGroupJson();
    }

    /**
     * 建组（本机作为第一台设备；canHost 固定 true）。
     *
     * @param deviceId   本机设备 id（界面传 Settings 里那份，保证与客户端身份一致）
     * @param deviceName 设备显示名
     * @param groupName  组名（可空）
     * @return JSON：{ok:true, group, deviceToken, invite, certFingerprint, pair} 或失败 JSON
     */
    public static String createGroupJson(String deviceId, String deviceName, String groupName) {
        HostServer current = server;
        if (current == null) return notRunning();
        return current.localCreateJson(deviceId, deviceName, groupName);
    }

    /**
     * 生成一次性配对码（10 分钟有效，一次性）。
     *
     * @return JSON：{ok:true, invite:{code,expiresAt}, certFingerprint, pair} 或失败 JSON
     */
    public static String inviteJson() {
        HostServer current = server;
        if (current == null) return notRunning();
        return current.localInviteJson();
    }

    /**
     * 移除组里的设备（主机自己不能移除）。
     *
     * @param deviceId 目标设备 id
     * @return JSON：{ok:true, group} 或失败 JSON
     */
    public static String revokeJson(String deviceId) {
        HostServer current = server;
        if (current == null) return notRunning();
        return current.localRevokeJson(deviceId);
    }

    /**
     * 本机页面把自己的记录推进主机（阶段 4 方案 B）。
     *
     * @param payload JSON：{@code {"records":[…]}} 或记录数组
     * @return JSON：成功 = 与 POST /api/host/import 同形；失败带 code
     */
    public static String importRecordsJson(String payload) {
        HostServer current = server;
        if (current == null) return notRunning();
        return current.localImportJson(payload);
    }

    /**
     * 把主机里的全量记录导给本机页面（阶段 4 方案 B）。
     *
     * @return JSON：成功 = 与 GET /api/host/export（以及 GET /api/state）同形；失败带 code
     */
    public static String exportStateJson() {
        HostServer current = server;
        if (current == null) return notRunning();
        return current.localExportJson();
    }

    /** @return 「主机没启动」的失败 JSON（与 HostServer 里那份文案同源） */
    private static String notRunning() {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("ok", Boolean.FALSE);
        body.put("code", "not_running");
        body.put("error", HostServer.MSG_NOT_RUNNING);
        return Json.write(body);
    }
}
