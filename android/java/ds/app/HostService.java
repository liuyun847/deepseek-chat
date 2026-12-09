package ds.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.util.List;

import ds.app.host.HostRuntime;
import ds.app.host.HostServer;
import ds.app.host.SelfSignedCert;

/**
 * 手机当数据主机的前台 Service（阶段 3 ①）：让主机在 App 退到后台、锁屏、甚至任务被划掉之后继续活着。
 *
 * 为什么必须是前台 Service
 * =========================
 * 阶段 1/2 的主机挂在 MainActivity 上，语义是「Activity 活着才能连」—— 用户按 Home 或者锁屏，
 * 进程随时会被系统回收，电脑端的同步就会变成「昨天还能连、今天连不上」。
 * 前台 Service 是 Android 上唯一被系统承认的「我有长期在跑的活」的声明：
 * 常驻通知 + START_STICKY，进程被低内存杀掉后系统还会把 Service 重建回来（onStartCommand 的 intent 为 null）。
 *
 * 职责边界
 * ========
 *   - 本类只管「进程活着 + 通知 + WakeLock + 系统重启后的恢复」；
 *   - 真正的监听器在 {@link HostServer}，实例由 {@link HostRuntime} 持有（Activity 与 Service 都只是访问者）；
 *   - 用户可见的开关仍然是 MainActivity 的 JS 桥，它先同步把主机拉起来（能立刻拿到结果给页面），
 *     再 {@link #ensureStarted} 让本 Service 接管生命周期 —— 这样桥的返回值语义与阶段 1/2 完全一致。
 *
 * 通知
 * ====
 *   - 标题固定为「手机同步主机运行中 · 端口 8788」，正文给访问地址与组状态，动作为「停止」；
 *   - 渠道重要性 IMPORTANCE_LOW（不发声、不弹横幅），符合「常驻状态」的预期；
 *   - Android 13+ 需要 POST_NOTIFICATIONS 才能真的显示出来。**没授权也不崩**：startForeground 照常执行，
 *     系统只是不画这条通知，主机功能完全不受影响（降级而不是失败）。
 *
 * 电耗
 * ====
 * 主机运行期间持一把 PARTIAL_WAKE_LOCK：锁屏后 CPU 才会继续调度 accept 线程与 TLS 握手，
 * 否则「屏幕一黑就连不上」会在真机上变成常态。代价是这段时间 CPU 不会深度休眠 ——
 * 这是「手机当常驻数据主机」不可避免的取舍，所以它只在主机运行时持有、停止即释放。
 */
@SuppressWarnings("deprecation") // Notification.Builder.addAction 在 minSdk 26 上仍是最省事的一行写法
public final class HostService extends Service {

    /** 打开主机（幂等；带 EXTRA_PORT 时同时改端口）。 */
    static final String ACTION_START = "ds.app.host.action.START";

    /** 关闭主机并结束本 Service（通知上的「停止」按钮走这条）。 */
    static final String ACTION_STOP = "ds.app.host.action.STOP";

    /** 端口参数（只在 ACTION_START 时有意义）。 */
    static final String EXTRA_PORT = "port";

    /** 常驻通知的 id（停止时按它撤掉）。 */
    private static final int NOTIFICATION_ID = 1001;

    /** 启动失败通知的 id（与常驻通知分开：一个是 ongoing，一个是可划掉的一次性提示）。 */
    private static final int FAILURE_NOTIFICATION_ID = 1002;

    /** 通知渠道 id。渠道一旦创建，重要性就由用户在系统设置里定，改代码不再影响已装设备。 */
    private static final String CHANNEL_ID = "host";

    /** logcat tag（与 MainActivity 的 debug 日志同一个 tag，方便一起 grep）。 */
    private static final String TAG = "DSApp";

    /** 主机运行期间持有的 CPU 锁；null = 没持有。 */
    private PowerManager.WakeLock wakeLock;

    /**
     * 让本 Service 起来并进入前台（幂等）。桥、通知、系统恢复都调它。
     *
     * 注意 API 26+ 必须用 startForegroundService：先 startService 再 startForeground 是允许的，
     * 但系统会在 5 秒内等不到 startForeground 就直接 ANR/杀进程 —— 所以 onStartCommand 一进来
     * 就先 startForeground，再去后台线程真的绑端口。
     *
     * @param context 任意 Context
     * @param port    端口（≤0 时用落盘值）
     */
    static void ensureStarted(Context context, int port) {
        if (context == null) return;
        Intent intent = new Intent(context, HostService.class).setAction(ACTION_START);
        if (port > 0) intent.putExtra(EXTRA_PORT, port);
        try {
            context.startForegroundService(intent);
        } catch (RuntimeException failure) {
            // 后台限制（Android 12+ 从后台起前台服务会抛 ForegroundServiceStartNotAllowedException）
            // 或系统正在重启：主机本身已经由调用方拉起来了，这里只丢一条日志，不让崩溃扩散。
            android.util.Log.w(TAG, "[host] 起前台服务失败：" + failure);
        }
    }

    /**
     * 停掉主机并结束本 Service。
     *
     * 用 stopService 而不是 startService(ACTION_STOP)：从后台 startService 在 API 26+ 同样受限，
     * 而 stopService 不受限制，语义也更准确（这里要的就是「结束这个 Service」）。
     * 「用户希望关掉」这个意图由调用方先写进 SharedPreferences（见 {@link HostPrefs#setEnabled}）。
     *
     * @param context 任意 Context
     */
    static void requestStop(Context context) {
        if (context == null) return;
        try {
            context.stopService(new Intent(context, HostService.class));
        } catch (RuntimeException failure) {
            android.util.Log.w(TAG, "[host] 停前台服务失败：" + failure);
        }
    }

    /**
     * 主机状态变了（换端口 / 建组 / 改口令）之后刷新常驻通知，让通知里的端口与组状态不至于过期。
     *
     * @param context 任意 Context
     */
    static void refreshNotification(Context context) {
        if (context == null) return;
        HostServer.Status status = HostRuntime.snapshot();
        if (status == null || !status.running) return;
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        ensureChannel(context);
        manager.notify(NOTIFICATION_ID, buildNotification(context, status, false));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            shutdown(true);
            return START_NOT_STICKY;
        }
        if (intent != null) {
            int port = intent.getIntExtra(EXTRA_PORT, 0);
            if (port >= 1024 && port <= 65535) HostPrefs.setPort(this, port);
        }
        // 先占住前台（系统只给 5 秒），再谈绑端口。此刻状态可能还是「上次的」，worker 会再刷一次
        HostServer.Status current = HostRuntime.snapshot();
        boolean restore = intent == null;
        if (!restore) {
            // 明确的 ACTION_START = 「用户要开着」。标记在这里自己写一份，而不是指望调用方先写：
            // 桥、adb、通知三条入口的到达顺序不该成为隐式约定（阶段 3 实测过这条）
            HostPrefs.setEnabled(this, true);
        } else if (!HostPrefs.enabled(this) && current == null) {
            // 系统重建（START_STICKY 的 intent 为 null）且没有落盘的「想开着」：没有恢复的理由
            // —— 多半是用户先关掉、进程之后才被回收。
            //
            // 这里**不能**先 startForeground：那是给「刚被 startForegroundService 拉起来、
            // 5 秒内必须进前台」的路径用的。本条是系统重启一个已经跑过的 Service，
            // 硬进前台只能拿一条「正在启动…」的假通知，等于给用户报一个不存在的运行状态。
            shutdown(false);
            return START_NOT_STICKY;
        }
        startForegroundCompat(buildNotification(this, current, false));
        startHostAsync();
        return START_STICKY;
    }

    /** @return 永远 null：只走 start/stop 与通知，不接受绑定 */
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /**
     * 用户在最近任务里划掉 App 时被调用。
     *
     * manifest 里 stopWithTask="false" 已经保证「划掉任务不结束 Service」，这里再显式实现一份
     * 是因为部分 ROM（含本机雷电 9 的实测）不看那个属性，只认这个回调。
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        android.util.Log.i(TAG, "[host] 任务被划掉，主机继续运行（端口 " + HostPrefs.port(this) + "）");
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        releaseWakeLock();
        // Service 结束 = 不再有人对「常驻」负责，监听必须一起收掉，否则端口占着却没有通知
        HostRuntime.stop();
        super.onDestroy();
    }

    // ── 启动/停止的实现 ──────────────────────────────────────────────────────

    /**
     * 在后台线程里真的绑端口：RSA 2048 首次生成要 0.3–1 秒，绝不能占主线程。
     *
     * @sideeffect 成功则持 WakeLock + 常驻通知；失败则撤掉前台状态、弹一条可划掉的失败通知并结束自己
     */
    private void startHostAsync() {
        final int port = HostPrefs.port(this);
        new Thread(new Runnable() {
            @Override
            public void run() {
                HostServer.Status status = HostRuntime.start(
                        HostPrefs.hostDir(HostService.this),
                        port,
                        HostPrefs.masterToken(HostService.this),
                        HostPrefs.localToken(HostService.this),
                        new HostServer.Log() {
                            @Override
                            public void line(String line) {
                                // 前台服务没有页面可回显，日志直接进 logcat（tag 与 Activity 的调试日志一致）
                                android.util.Log.i(TAG, "[host] " + line);
                            }
                        });
                HostPrefs.persistStatus(HostService.this, status);
                if (status.running) {
                    HostPrefs.setEnabled(HostService.this, true);
                    acquireWakeLock();
                    updateForeground(status);
                } else {
                    HostPrefs.setEnabled(HostService.this, false);
                    reportFailure(status);
                }
            }
        }, "ds-host-service").start();
    }

    /**
     * 停止并结束自己。
     *
     * @param userInitiated true = 用户点的（通知上的「停止」），要清掉「想开着」的标记；
     *                      false = 内部判定没必要继续跑（标记已经是关的）
     */
    private void shutdown(boolean userInitiated) {
        if (userInitiated) {
            HostPrefs.setEnabled(this, false);
            android.util.Log.i(TAG, "[host] 用户从通知停止主机");
        }
        releaseWakeLock();
        HostRuntime.stop();
        stopForeground(true);
        stopSelf();
    }

    // ── 通知 ────────────────────────────────────────────────────────────────

    /**
     * 建通知渠道（幂等）。IMPORTANCE_LOW：不发声、不出横幅，符合「常驻状态」的定位。
     *
     * @param context 任意 Context
     */
    private static void ensureChannel(Context context) {
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "手机同步主机",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("手机作为局域网同步主机运行时显示的常驻通知");
        channel.setShowBadge(false);
        channel.setSound(null, null);
        manager.createNotificationChannel(channel);
    }

    /**
     * 组装通知。
     *
     * @param context 任意 Context
     * @param status  当前状态（可为 null：Service 刚起来、还没绑端口）
     * @param failed  true = 这是启动失败的通知（可划掉、不常驻）
     * @return 通知
     */
    private static Notification buildNotification(Context context, HostServer.Status status, boolean failed) {
        int port = status != null && status.port > 0 ? status.port : HostPrefs.port(context);
        Notification.Builder builder = new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_host_notification)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setAutoCancel(failed);
        if (failed) {
            String reason = status == null || status.error.isEmpty() ? "未知原因" : status.error;
            builder.setContentTitle("手机同步主机启动失败")
                    .setContentText(reason)
                    .setOngoing(false)
                    .setCategory(Notification.CATEGORY_ERROR);
            return builder.build();
        }
        builder.setContentTitle("手机同步主机运行中 · 端口 " + port)
                .setContentText(describe(status, port))
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(openAppIntent(context));
        if (status != null && status.running) {
            builder.addAction(0, "停止", stopIntent(context));
        }
        return builder.build();
    }

    /**
     * 通知正文：访问地址 + 组状态 + 已处理请求数（一行内放得下，超出由系统截断）。
     *
     * @param status 状态（可 null）
     * @param port   端口
     * @return 一行文本
     */
    private static String describe(HostServer.Status status, int port) {
        if (status == null || !status.running) return "正在启动…（端口 " + port + "）";
        StringBuilder text = new StringBuilder();
        text.append("https://").append(firstLanIp()).append(':').append(port);
        if (status.groupId == null || status.groupId.isEmpty()) {
            text.append(" · 未入组");
        } else {
            text.append(" · 已入组 ").append(status.groupDevices).append(" 台");
        }
        text.append(" · 已处理 ").append(status.requests).append(" 次请求");
        return text.toString();
    }

    /**
     * @return 第一个非回环 IPv4（拿不到就给 127.0.0.1，通知文案不该因此空着）
     */
    private static String firstLanIp() {
        List<String> ips = SelfSignedCert.localIpv4Addresses();
        return ips.isEmpty() ? "127.0.0.1" : ips.get(0);
    }

    /**
     * 点通知打开 App。
     *
     * @param context 任意 Context
     * @return PendingIntent
     */
    private static PendingIntent openAppIntent(Context context) {
        Intent intent = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(context, 0, intent, pendingFlags());
    }

    /**
     * 通知上的「停止」动作。
     *
     * @param context 任意 Context
     * @return PendingIntent（目标就是本 Service 的 ACTION_STOP）
     */
    private static PendingIntent stopIntent(Context context) {
        Intent intent = new Intent(context, HostService.class).setAction(ACTION_STOP);
        return PendingIntent.getService(context, 1, intent, pendingFlags());
    }

    /**
     * @return PendingIntent 的标志：API 23+ 必须显式给 IMMUTABLE，否则 API 31+ 直接抛
     */
    private static int pendingFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
    }

    /**
     * 进入前台（带 dataSync 类型）。
     *
     * Android 14 起前台服务必须声明类型；类型既可以从 manifest 的
     * android:foregroundServiceType 读，也可以在这里显式传。显式传的好处是
     * 「代码和清单不一致」会立刻炸出来，而不是悄悄地按另一种类型跑。
     *
     * @param notification 常驻通知
     */
    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    /**
     * 把常驻通知刷成最新状态。
     *
     * @param status 当前状态
     */
    private void updateForeground(HostServer.Status status) {
        Notification notification = buildNotification(this, status, false);
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTIFICATION_ID, notification);
    }

    /**
     * 启动失败：撤掉前台状态，留一条可划掉的错误通知，然后结束自己。
     *
     * 为什么结束自己而不是挂着：端口被占这类错误重试也不会好，挂着一个「运行中」的常驻通知
     * 反而是误导；用户改完端口再打开开关就是了。
     *
     * @param status 失败的状态（error 里有原因）
     */
    private void reportFailure(HostServer.Status status) {
        releaseWakeLock();
        stopForeground(true);
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(FAILURE_NOTIFICATION_ID, buildNotification(this, status, true));
        }
        android.util.Log.w(TAG, "[host] 前台服务启动失败：" + status.error);
        stopSelf();
    }

    // ── WakeLock ────────────────────────────────────────────────────────────

    /**
     * 持有 CPU 锁（幂等）。
     *
     * @sideeffect CPU 在锁屏后不再深度休眠，直到 {@link #releaseWakeLock()}
     */
    private void acquireWakeLock() {
        if (wakeLock != null) return;
        PowerManager manager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (manager == null) return;
        PowerManager.WakeLock lock =
                manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ds:host");
        lock.setReferenceCounted(false);
        try {
            lock.acquire();
            wakeLock = lock;
        } catch (RuntimeException failure) {
            android.util.Log.w(TAG, "[host] 取 WakeLock 失败（主机仍会运行，锁屏后可能被挂起）：" + failure);
        }
    }

    /** 释放 CPU 锁（没有持有时什么也不做）。 */
    private void releaseWakeLock() {
        PowerManager.WakeLock lock = wakeLock;
        wakeLock = null;
        if (lock == null) return;
        try {
            if (lock.isHeld()) lock.release();
        } catch (RuntimeException failure) {
            android.util.Log.w(TAG, "[host] 释放 WakeLock 失败：" + failure);
        }
    }
}
