package ds.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

import ds.app.host.HostServer;

/**
 * 数据主机的本机配置与数据目录（阶段 3）。
 *
 * 为什么单独一个类：这些值现在有三个读者 —— MainActivity（JS 桥与 adb 入口）、
 * HostService（系统重启 Service 后要能从落盘值恢复）、以及将来加设置项时的界面。
 * 三处各写一份 key 字符串，迟早会出现「写的是 host_port、读的是 hostPort」这种玄学问题。
 *
 * 键名与阶段 1/2 完全一致（host_port / host_cert_fingerprint / host_master_token），
 * 已装在用户手机上的应用升级后直接沿用旧值，不需要迁移。
 *
 * 为什么 host_enabled 要落盘：START_STICKY 的语义是「进程被系统杀掉后重建 Service」，
 * 系统重启时 onStartCommand 拿到的 intent 是 null —— 只有这个标记能回答「上次用户是想开着还是关着」。
 */
final class HostPrefs {

    /** SharedPreferences 文件名（与本机其它配置同一份）。 */
    static final String PREFS = "dsapp";

    /** 上次使用的端口。 */
    private static final String KEY_PORT = "host_port";

    /** 上次生成的证书指纹（64 位小写十六进制），用来发现「证书被重建过」。 */
    private static final String KEY_FINGERPRINT = "host_cert_fingerprint";

    /** 主口令（空串 = 没设）。 */
    private static final String KEY_TOKEN = "host_master_token";

    /** 用户是否希望主机一直开着（START_STICKY 重启时据此恢复）。 */
    private static final String KEY_ENABLED = "host_enabled";

    /** 本机在自家组里的设备 id（建组时写入；界面重复建组要沿用同一个 id）。 */
    private static final String KEY_DEVICE_ID = "host_device_id";

    /**
     * 本机设备令牌（建组时服务端签发）。
     *
     * 只落本机 SharedPreferences：group.json 里存的是它的 SHA-256。
     * 阶段 3 ② 还不消费它；留着的理由是「令牌只签发一次」，丢了就再也拿不回来，
     * 而阶段 4 要把手机自己的 IndexedDB 数据接进这台主机，那时就需要以本机设备身份访问 /api/state。
     */
    private static final String KEY_DEVICE_TOKEN = "host_device_token";

    /**
     * 本机内部口令（阶段 4）：/api/host/import 与 /api/host/export 的凭证。
     *
     * 它与主口令是两件事：主口令是「人输入、给局域网设备当管理员」，
     * 这个是「设备自己生成、只有本机回环能用」。页面本身也不该拿到它 ——
     * 页面走的是桥（HostRuntime → HostServer.localImportJson），与 HTTP 无关；
     * 它存在只是为了让 curl / 桌面脚本能验那两个端点。
     */
    private static final String KEY_LOCAL_TOKEN = "host_local_token";

    /** 证书与私钥的落盘目录名（在 getFilesDir() 下，应用私有目录）。 */
    private static final String HOST_DIR = "host";

    private HostPrefs() {
    }

    /**
     * @param context 任意 Context
     * @return 本机配置
     */
    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** @param context 任意 Context @return 监听端口（默认 8788） */
    static int port(Context context) {
        return prefs(context).getInt(KEY_PORT, HostServer.DEFAULT_PORT);
    }

    /** @param context 任意 Context @param port 端口 */
    static void setPort(Context context, int port) {
        prefs(context).edit().putInt(KEY_PORT, port).apply();
    }

    /** @param context 任意 Context @return 上次的证书指纹；没有时空串 */
    static String fingerprint(Context context) {
        String value = prefs(context).getString(KEY_FINGERPRINT, "");
        return value == null ? "" : value;
    }

    /** @param context 任意 Context @param fingerprint 指纹（空串表示清掉） */
    static void setFingerprint(Context context, String fingerprint) {
        prefs(context).edit().putString(KEY_FINGERPRINT, fingerprint == null ? "" : fingerprint).apply();
    }

    /** @param context 任意 Context @return 主口令明文（空串 = 没设） */
    static String masterToken(Context context) {
        String value = prefs(context).getString(KEY_TOKEN, "");
        return value == null ? "" : value;
    }

    /** @param context 任意 Context @param token 主口令（空串 = 清除） */
    static void setMasterToken(Context context, String token) {
        prefs(context).edit().putString(KEY_TOKEN, token == null ? "" : token).apply();
    }

    /** @param context 任意 Context @return 用户是否希望主机常开 */
    static boolean enabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    /** @param context 任意 Context @param enabled 是否希望主机常开 */
    static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    /** @param context 任意 Context @return 本机设备 id（没建过组为空串） */
    static String deviceId(Context context) {
        String value = prefs(context).getString(KEY_DEVICE_ID, "");
        return value == null ? "" : value;
    }

    /** @param context 任意 Context @param deviceId 本机设备 id */
    static void setDeviceId(Context context, String deviceId) {
        prefs(context).edit().putString(KEY_DEVICE_ID, deviceId == null ? "" : deviceId).apply();
    }

    /** @param context 任意 Context @return 本机设备令牌（没建过组为空串） */
    static String deviceToken(Context context) {
        String value = prefs(context).getString(KEY_DEVICE_TOKEN, "");
        return value == null ? "" : value;
    }

    /** @param context 任意 Context @param token 本机设备令牌 */
    static void setDeviceToken(Context context, String token) {
        prefs(context).edit().putString(KEY_DEVICE_TOKEN, token == null ? "" : token).apply();
    }

    /**
     * 本机内部口令；第一次调用时随机生成并落盘，之后一直复用。
     *
     * 为什么必须落盘：主机进程可能被系统杀掉后由 START_STICKY 重建，口令若只存内存，
     * 重建后与「已经把它交出去的那一方」不一致，/api/host/* 就会静默变成一律 401。
     *
     * 为什么 32 位十六进制：这只是「本机回环 + 设备自己」的凭证，不是对外口令；
     * 128 位随机量足够挡住同机其它应用随手猜（何况它还有回环这一道闸）。
     *
     * @param context 任意 Context
     * @return 口令（非空）
     */
    static String localToken(Context context) {
        String existing = prefs(context).getString(KEY_LOCAL_TOKEN, "");
        if (existing != null && !existing.trim().isEmpty()) return existing.trim();
        byte[] random = new byte[16];
        new java.security.SecureRandom().nextBytes(random);
        StringBuilder hex = new StringBuilder(random.length * 2);
        for (byte b : random) hex.append(String.format("%02x", b));
        String token = hex.toString();
        prefs(context).edit().putString(KEY_LOCAL_TOKEN, token).apply();
        return token;
    }

    /**
     * 把一次启动的端口与证书指纹落盘（进程重启后界面仍能显示上次用的是哪个端口、哪张证书）。
     *
     * @param context 任意 Context
     * @param status  启动后的状态（指纹为空时只落端口）
     */
    static void persistStatus(Context context, HostServer.Status status) {
        if (status == null) return;
        prefs(context).edit()
                .putInt(KEY_PORT, status.port)
                .putString(KEY_FINGERPRINT, status.certFingerprint == null ? "" : status.certFingerprint)
                .apply();
    }

    /**
     * @param context 任意 Context
     * @return 证书与数据的落盘目录（不存在时由 HostServer.start 创建）
     */
    static File hostDir(Context context) {
        return new File(context.getFilesDir(), HOST_DIR);
    }
}
