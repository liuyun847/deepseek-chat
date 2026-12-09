package dstools;

import java.io.File;
import java.security.Signature;

import ds.app.host.HostServer;
import ds.app.host.SelfSignedCert;

/**
 * 桌面 JVM 上的自签证书/主机自检工具（只给开发期用，不进 APK）。
 *
 * 为什么需要它
 * ============
 * 「手机当数据主机」的证书是在设备上生成的，而设备上几乎没有可用的调试手段：
 * openssl 不在里面，logcat 又不适合看二进制。所以用同一份 ds.app.host.SelfSignedCert
 * 在电脑上把证书生成一遍，再用真 openssl 逐项验（SAN / 有效期 / 指纹 / 私钥与证书配对），
 * 以及把 HostServer 真起起来用 curl -k + openssl s_client 打通一次 TLS。
 * 电脑上通过 = DER 编码器没问题 = 手机上只可能栽在 Android 特有的 KeyStore/JSSE 差异上，
 * 那是设备验证（阶段 1 的验收 c/d）要覆盖的部分。
 *
 * 调用方：tools/host-cert-check.ps1。本类只做「干活 + 按 KEY=VALUE 输出」，判定在 PowerShell 里。
 *
 * 参数
 *   --dir <路径>        证书目录（默认 ./build/hostcert-check）
 *   --cn <名字>         主题 CN（默认 deepseek-chat-host）
 *   --days <天数>       有效期（默认 3650）
 *   --bits <位数>       RSA 位数（默认 2048）
 *   --force             忽略已有证书，重新生成
 *   --serve <端口>      生成后在该端口真起一个 HTTPS 服务
 *   --serve-ms <毫秒>   服务最多跑多久（默认 8000；配合 --serve 用）
 *
 * 输出（每行一个 KEY=VALUE，供 PowerShell 解析）：
 *   CERT_DER_SHA256 / CERT_PATH / KEY_PATH / CERT_SUBJECT / CERT_SAN /
 *   CERT_NOT_BEFORE / CERT_NOT_AFTER / CREATED / KEY_MATCH /
 *   SERVE_READY / SERVE_DONE
 */
public final class HostCertCli {

    private HostCertCli() {
    }

    /**
     * 入口。
     *
     * @param args 见类注释
     * @throws Exception 任何失败都直接抛给 JVM（退出码非 0，PowerShell 会看到）
     */
    public static void main(String[] args) throws Exception {
        String dir = "build/hostcert-check";
        String commonName = SelfSignedCert.DEFAULT_COMMON_NAME;
        int days = SelfSignedCert.DEFAULT_VALID_DAYS;
        int bits = SelfSignedCert.DEFAULT_KEY_BITS;
        boolean force = false;
        int servePort = 0;
        int serveMs = 8000;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--dir".equals(arg)) {
                dir = next(args, ++i, arg);
            } else if ("--cn".equals(arg)) {
                commonName = next(args, ++i, arg);
            } else if ("--days".equals(arg)) {
                days = Integer.parseInt(next(args, ++i, arg));
            } else if ("--bits".equals(arg)) {
                bits = Integer.parseInt(next(args, ++i, arg));
            } else if ("--force".equals(arg)) {
                force = true;
            } else if ("--serve".equals(arg)) {
                servePort = Integer.parseInt(next(args, ++i, arg));
            } else if ("--serve-ms".equals(arg)) {
                serveMs = Integer.parseInt(next(args, ++i, arg));
            } else {
                throw new IllegalArgumentException("不认识的参数：" + arg);
            }
        }

        File certDir = new File(dir).getAbsoluteFile();
        if (force) {
            new File(certDir, SelfSignedCert.CERT_FILE).delete();
            new File(certDir, SelfSignedCert.KEY_FILE).delete();
        }
        if (!certDir.isDirectory() && !certDir.mkdirs() && !certDir.isDirectory()) {
            throw new IllegalStateException("建不了目录：" + certDir);
        }

        SelfSignedCert.CertBundle bundle = SelfSignedCert.loadOrCreate(certDir, commonName, days, bits);

        System.out.println("CERT_DER_SHA256=" + bundle.fingerprint);
        System.out.println("CERT_PATH=" + new File(certDir, SelfSignedCert.CERT_FILE).getAbsolutePath());
        System.out.println("KEY_PATH=" + new File(certDir, SelfSignedCert.KEY_FILE).getAbsolutePath());
        System.out.println("CERT_SUBJECT=" + bundle.subjectDn);
        System.out.println("CERT_SAN=" + bundle.subjectAltNames);
        System.out.println("CERT_NOT_BEFORE=" + SelfSignedCert.isoTime(bundle.notBeforeMillis));
        System.out.println("CERT_NOT_AFTER=" + SelfSignedCert.isoTime(bundle.notAfterMillis));
        System.out.println("CREATED=" + bundle.created);
        System.out.println("KEY_MATCH=" + keyMatchesCert(bundle));

        if (servePort > 0) {
            HostServer server = new HostServer(certDir, servePort);
            HostServer.Status status = server.start();
            if (!status.running) {
                throw new IllegalStateException("主机没起来：" + status.error);
            }
            System.out.println("SERVE_READY=" + status.port + " " + status.certFingerprint);
            System.out.flush();
            Thread.sleep(serveMs);
            HostServer.Status after = server.snapshot();
            System.out.println("SERVE_DONE=" + after.requests);
            server.stop();
        }
    }

    /**
     * 私钥与证书是不是一对：用私钥签一段数据、用证书里的公钥验。
     *
     * 这比「两次生成都成功」有力得多 —— 证书里的公钥抄错一位，TLS 握手期才会暴露。
     *
     * @param bundle 证书与私钥
     * @return true = 配对
     */
    private static boolean keyMatchesCert(SelfSignedCert.CertBundle bundle) {
        try {
            byte[] data = "deepseek-chat-host".getBytes("UTF-8");
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(bundle.privateKey);
            signer.update(data);
            byte[] signature = signer.sign();
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(bundle.certificate.getPublicKey());
            verifier.update(data);
            return verifier.verify(signature);
        } catch (Exception e) {
            System.out.println("KEY_MATCH_ERROR=" + e);
            return false;
        }
    }

    /**
     * 取下一个参数值。
     *
     * @param args 全部参数
     * @param index 当前下标
     * @param flag  正在解析的开关（仅用于报错）
     * @return 值
     */
    private static String next(String[] args, int index, String flag) {
        if (index >= args.length) throw new IllegalArgumentException(flag + " 缺少取值");
        return args[index];
    }
}
