package dstools;

import java.io.File;
import java.io.IOException;

import ds.app.host.HostServer;
import ds.app.host.SelfSignedCert;

/**
 * 桌面 JVM 上的「手机主机」测试桩（只给开发期用，不进 APK）。
 *
 * 为什么需要它
 * ============
 * 阶段 2 的验收核心是「手机端与电脑版逐字段一致」。手机上既没法起电脑版，也没法逐字段 diff，
 * 所以这里用**同一份** ds.app.host.* 源码在电脑上把主机起起来（真 TLS、真 HTTP、真数据文件），
 * 再由 tools/host-sync-check.ps1 给两端发同一串请求做对拍。
 *
 * 与 HostCertCli 的分工
 * ====================
 *   HostCertCli 只验证书/TLS 骨架（阶段 1 的验收 a）；
 *   本类负责把**整套协议**起起来：数据文件、组文件、主口令、监听地址都能指定，
 *   这样才可能让「同一串请求」分别打到手机端（Java）与电脑版（Node）。
 *
 * 参数
 *   --dir &lt;路径&gt;        数据目录（cert.pem/key.pem/sync-data.json/group.json 都在这儿）
 *   --port &lt;端口&gt;       监听端口
 *   --bind &lt;地址&gt;       监听地址（默认 127.0.0.1；给 0.0.0.0 会进「严格鉴权」模式）
 *   --token &lt;口令&gt;      主口令（空 = 不设）
 *   --local-token &lt;令&gt;  本机内部口令（阶段 4 的 /api/host/*；空 = 关掉那两个端点）
 *   --public-host &lt;h:p&gt;  显式对外地址（配对串用）
 *   --serve-ms &lt;毫秒&gt;    最多跑多久（默认 120000）
 *   --no-stdin-stop      不监听 stdin（默认 stdin 关闭即退出，方便脚本确定性收尾）
 *
 * 输出（每行一个 KEY=VALUE，供 PowerShell 解析；[host] 开头的是日志）
 *   CERT_DER_SHA256 / DATA_FILE / GROUP_FILE / BIND / PORT / STRICT_AUTH /
 *   SERVE_READY / SERVE_DONE
 */
public final class HostSyncCli {

    private HostSyncCli() {
    }

    /**
     * 入口。
     *
     * @param args 见类注释
     * @throws Exception 任何失败都直接抛给 JVM（退出码非 0，PowerShell 会看到）
     */
    public static void main(String[] args) throws Exception {
        String dir = "build/host-sync-check";
        int port = 0;
        String bind = "127.0.0.1";
        String token = "";
        String localToken = "";
        String publicHost = "";
        long serveMs = 120000L;
        boolean stdinStop = true;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--dir".equals(arg)) {
                dir = next(args, ++i, arg);
            } else if ("--port".equals(arg)) {
                port = Integer.parseInt(next(args, ++i, arg));
            } else if ("--bind".equals(arg)) {
                bind = next(args, ++i, arg);
            } else if ("--token".equals(arg)) {
                token = next(args, ++i, arg);
            } else if ("--local-token".equals(arg)) {
                localToken = next(args, ++i, arg);
            } else if ("--public-host".equals(arg)) {
                publicHost = next(args, ++i, arg);
            } else if ("--serve-ms".equals(arg)) {
                serveMs = Long.parseLong(next(args, ++i, arg));
            } else if ("--no-stdin-stop".equals(arg)) {
                stdinStop = false;
            } else {
                throw new IllegalArgumentException("不认识的参数：" + arg);
            }
        }

        File dataDir = new File(dir).getAbsoluteFile();
        if (!dataDir.isDirectory() && !dataDir.mkdirs() && !dataDir.isDirectory()) {
            throw new IllegalStateException("建不了目录：" + dataDir);
        }
        SelfSignedCert.CertBundle bundle = SelfSignedCert.loadOrCreate(dataDir,
                SelfSignedCert.DEFAULT_COMMON_NAME, SelfSignedCert.DEFAULT_VALID_DAYS,
                SelfSignedCert.DEFAULT_KEY_BITS);

        HostServer server = new HostServer(dataDir, port);
        server.setBindAddress(bind);
        server.setMasterToken(token);
        server.setLocalToken(localToken);
        server.setPublicHost(publicHost);
        server.setLogger(new HostServer.Log() {
            @Override
            public void line(String line) {
                System.out.println("[host] " + line);
                System.out.flush();
            }
        });

        HostServer.Status status = server.start();
        if (!status.running) {
            throw new IllegalStateException("主机没起来：" + status.error);
        }
        System.out.println("CERT_DER_SHA256=" + bundle.fingerprint);
        System.out.println("DATA_FILE=" + new File(dataDir, "sync-data.json").getAbsolutePath());
        System.out.println("GROUP_FILE=" + new File(dataDir, "group.json").getAbsolutePath());
        System.out.println("BIND=" + status.bindAddress);
        System.out.println("PORT=" + status.port);
        System.out.println("STRICT_AUTH=" + status.strictAuth);
        System.out.println("LOCAL_HOST_ROUTES=" + (localToken.isEmpty() ? "off" : "on"));
        System.out.println("SERVE_READY=" + status.port + " " + status.certFingerprint);
        System.out.flush();

        long deadline = System.currentTimeMillis() + serveMs;
        if (stdinStop) {
            // 脚本收尾时关掉子进程的 stdin，这里立刻看到 EOF 并退出（比 sleep 固定时长确定）
            try {
                while (System.in.read() >= 0) {
                    // 有输入就丢掉：本工具只把 stdin 当成「还活着」的信号
                }
            } catch (IOException ignored) {
                // stdin 被关掉也就是退出信号
            }
        } else {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(50L);
            }
        }

        HostServer.Status after = server.snapshot();
        System.out.println("SERVE_DONE=" + after.requests);
        System.out.println("RECORDS=" + after.records);
        System.out.println("GROUP_DEVICES=" + after.groupDevices);
        System.out.flush();
        server.stop();
    }

    /**
     * 取下一个参数值。
     *
     * @param args  全部参数
     * @param index 当前下标
     * @param flag  正在解析的开关（仅用于报错）
     * @return 值
     */
    private static String next(String[] args, int index, String flag) {
        if (index >= args.length) throw new IllegalArgumentException(flag + " 缺少取值");
        return args[index];
    }
}
