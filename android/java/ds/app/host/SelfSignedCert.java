package ds.app.host;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * 自签 X.509 v3 证书 + RSA 2048 私钥的生成、落盘与读取（纯 JDK，零第三方依赖）。
 *
 * 为什么要自己生成
 * ================
 * 「手机当数据主机」意味着手机要自己提供 HTTPS 服务，而 TLS 服务端必须有证书。
 * 电脑版是 node sync-server/gen-cert.mjs 调系统 openssl 生成一次；手机上没有 openssl，
 * 也不能调用外部进程，只能在进程内造 DER（sun.security.x509 不在 android.jar 里，
 * BouncyCastle 又是 4 MB 的依赖，见 Der 的类注释）。因此本类 = Der 写入器 + X.509 结构。
 *
 * 指纹口径（与电脑版逐字节一致，最要紧的一条）
 * ============================================
 * 指纹 = 整张证书 DER 的 SHA-256，输出 64 位**小写十六进制、无分隔符**
 * （等价于 openssl x509 -fingerprint -sha256，但不要冒号）。这与
 * sync-server/cert-fingerprint.mjs 的 certFingerprintFromDer、以及
 * MainActivity.onReceivedSslError 里把 cert.getEncoded() 做 SHA-256 再比对的那套判据
 * 完全同一口径 —— 手机当主机时，配对串里的 f= 字段填的就是本类 output 的 fingerprint。
 * 改口径 = 所有已配对设备立刻连不上，所以这里只允许改实现、不允许改格式。
 *
 * 证书形状（与电脑版 openssl req -x509 的默认产出对齐）
 * ====================================================
 *   version           v3
 *   signature         sha256WithRSAEncryption (1.2.840.113549.1.1.11)
 *   subject/issuer    CN=deepseek-chat-host（自签，两者相同）
 *   validity          从现在前推 1 天到 +3650 天（前推一天是为了容掉手机与电脑的时钟差）
 *   basicConstraints  critical, CA:TRUE  —— 与 openssl req -x509 一致，使它自己能当信任锚
 *   keyUsage          critical, digitalSignature + keyEncipherment + keyCertSign + cRLSign
 *   subjectKeyIdentifier   公钥 DER 的 SHA-1（RFC 5280 4.2.1.2 方法一）
 *   authorityKeyIdentifier 同上（自签证书的签发者就是自己）
 *   subjectAltName    DNS:localhost + IP:127.0.0.1 + 本机所有非回环 IPv4
 *
 * 为什么 CA:TRUE 而不是 CA:FALSE：电脑版证书就是这么签的（openssl req -x509 默认加
 * basicConstraints=critical,CA:TRUE），而「CA 证书不能当叶子用」这类挑剔只出现在少数
 * 客户端；反过来把自签叶子塞进信任库当锚时，CA:FALSE 反而更容易被 OpenSSL/Node 拒。
 * 两种都试过之后选与电脑版一致的那一种，对拍成本最低。
 *
 * 私钥：RSA 2048，PKCS#8（PrivateKey#getEncoded 的原生输出），PEM 头是 PRIVATE KEY。
 * 不加密 —— 文件放在应用私有目录（getFilesDir/host/），并且落盘时再次收窄权限。
 *
 * 本类不依赖任何 Android API，所以桌面 JVM 也能直接编译运行：
 * tools/host-cert-check.ps1 就是这样在电脑上把同一份逻辑跑一遍、再用 openssl 验 DER 的
 * （手机上不好调试证书，这是唯一的实际验证途径）。
 */
public final class SelfSignedCert {

    /** 证书文件名（PEM）。与电脑版 sync-server/tls/cert.pem 同名，方便对拍与文档统一。 */
    public static final String CERT_FILE = "cert.pem";

    /** 私钥文件名（PKCS#8 PEM）。 */
    public static final String KEY_FILE = "key.pem";

    /** 默认 CN。与电脑版的 deepseek-chat-sync 区分开：一个是同步服务，一个是手机数据主机。 */
    public static final String DEFAULT_COMMON_NAME = "deepseek-chat-host";

    /** RSA 位数。2048 是「手机 1 秒内能生成、又不至于被嫌弃」的折中。 */
    public static final int DEFAULT_KEY_BITS = 2048;

    /** 有效期天数，与电脑版 gen-cert.mjs 的 -days 3650 保持一致。 */
    public static final int DEFAULT_VALID_DAYS = 3650;

    /** 一天多少毫秒。 */
    private static final long ONE_DAY = 24L * 60L * 60L * 1000L;

    // ── 用到的 OID（只列证书里真出现的，别在这里堆字典）────────────────────
    private static final String OID_SHA256_WITH_RSA = "1.2.840.113549.1.1.11";
    private static final String OID_RSA_ENCRYPTION = "1.2.840.113549.1.1.1";
    private static final String OID_AT_COMMON_NAME = "2.5.4.3";
    private static final String OID_BASIC_CONSTRAINTS = "2.5.29.19";
    private static final String OID_KEY_USAGE = "2.5.29.15";
    private static final String OID_SUBJECT_KEY_IDENTIFIER = "2.5.29.14";
    private static final String OID_AUTHORITY_KEY_IDENTIFIER = "2.5.29.35";
    private static final String OID_SUBJECT_ALT_NAME = "2.5.29.17";

    /** keyUsage 的位串内容：digitalSignature(0) + keyEncipherment(2) + keyCertSign(5) + cRLSign(6)。 */
    private static final byte[] KEY_USAGE_BITS = new byte[]{(byte) 0xA6};

    private SelfSignedCert() {
    }

    /**
     * 一次生成/读取的结果。字段全部只读；PEM、指纹、SAN 文本都在构造时算好，
     * 免得调用方各算一遍又各算得不一样（这正是电脑版 cert-fingerprint.mjs 单独成文件的原因）。
     */
    public static final class CertBundle {

        /** 证书 DER（不含 PEM 头尾）。指纹就是对它做 SHA-256。 */
        public final byte[] certDer;

        /** 证书 PEM 全文（含 BEGIN/END 行与结尾换行）。 */
        public final String certPem;

        /** 私钥 PEM 全文（PKCS#8）。**不要打印、不要进日志。** */
        public final String keyPem;

        /** 规范指纹：64 位小写十六进制、无分隔符。 */
        public final String fingerprint;

        /** 解析后的证书对象（用来喂 KeyStore / 读有效期）。 */
        public final X509Certificate certificate;

        /** 私钥对象。 */
        public final PrivateKey privateKey;

        /** subject DN 文本，例如 CN=deepseek-chat-host。 */
        public final String subjectDn;

        /** SAN 文本，例如 DNS:localhost,IP:127.0.0.1,IP:192.168.1.5（只用于状态展示）。 */
        public final String subjectAltNames;

        /** notBefore（UTC 毫秒）。 */
        public final long notBeforeMillis;

        /** notAfter（UTC 毫秒）。 */
        public final long notAfterMillis;

        /** true = 本次调用刚生成；false = 从磁盘读回来的旧证书。 */
        public final boolean created;

        private CertBundle(byte[] certDer, X509Certificate certificate, PrivateKey privateKey,
                           boolean created) {
            this.certDer = certDer;
            this.certificate = certificate;
            this.privateKey = privateKey;
            this.fingerprint = fingerprintOf(certDer);
            this.certPem = toPem(certDer, "CERTIFICATE");
            this.keyPem = toPem(privateKey.getEncoded(), "PRIVATE KEY");
            this.subjectDn = certificate.getSubjectX500Principal().getName();
            this.subjectAltNames = describeSan(certificate);
            this.notBeforeMillis = certificate.getNotBefore().getTime();
            this.notAfterMillis = certificate.getNotAfter().getTime();
            this.created = created;
        }
    }

    // ── 生成 ───────────────────────────────────────────────────────────────

    /**
     * 生成一张自签证书（当场生成新密钥对）。
     *
     * @param commonName 主题 CN，空则用 {@link #DEFAULT_COMMON_NAME}
     * @param dnsNames   SAN 里的 DNS 名（可为 null）
     * @param ips        SAN 里的 IP 字面量（可为 null；IPv4 与 IPv6 都支持）
     * @param validDays  有效期天数，≤0 时用 {@link #DEFAULT_VALID_DAYS}
     * @param keyBits    RSA 位数，≤0 时用 {@link #DEFAULT_KEY_BITS}
     * @return 证书与私钥（created = true）
     * @throws GeneralSecurityException 平台不支持 RSA/2048/SHA256withRSA 时
     */
    public static CertBundle generate(String commonName, List<String> dnsNames, List<String> ips,
                                      int validDays, int keyBits) throws GeneralSecurityException {
        int bits = keyBits > 0 ? keyBits : DEFAULT_KEY_BITS;
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(bits, new SecureRandom());
        KeyPair keyPair = generator.generateKeyPair();
        return fromKeyPair(keyPair, commonName, dnsNames, ips, validDays);
    }

    /**
     * 用现成的密钥对签一张自签证书（分离出来是为了让自检能复用同一份实现）。
     *
     * @param keyPair    密钥对（必须是 RSA）
     * @param commonName 主题 CN
     * @param dnsNames   SAN 的 DNS 名
     * @param ips        SAN 的 IP 字面量
     * @param validDays  有效期天数
     * @return 证书与私钥（created = true）
     * @throws GeneralSecurityException 签名或解析失败
     */
    public static CertBundle fromKeyPair(KeyPair keyPair, String commonName, List<String> dnsNames,
                                         List<String> ips, int validDays) throws GeneralSecurityException {
        String cn = commonName == null || commonName.trim().isEmpty()
                ? DEFAULT_COMMON_NAME : commonName.trim();
        int days = validDays > 0 ? validDays : DEFAULT_VALID_DAYS;

        long now = System.currentTimeMillis();
        // 前推一天：手机/电脑时钟常有几小时偏差，notBefore 卡在「现在」会让刚生成的证书立刻
        // 在另一台机器上被判「尚未生效」。
        long notBefore = now - ONE_DAY;
        long notAfter = now + days * ONE_DAY;

        RSAPublicKey publicKey = (RSAPublicKey) keyPair.getPublic();
        byte[] rsaPublicKey = Der.sequence(
                Der.integer(publicKey.getModulus().toByteArray()),
                Der.integer(publicKey.getPublicExponent().toByteArray()));
        byte[] subjectPublicKeyInfo = Der.sequence(
                algorithmIdentifier(OID_RSA_ENCRYPTION),
                Der.bitString(rsaPublicKey, 0));
        // SKI 的口径：公钥 BIT STRING 的内容（即上面的 PKCS#1 RSAPublicKey）之 SHA-1
        byte[] subjectKeyId = sha1(rsaPublicKey);
        byte[] name = name(cn);
        byte[] signatureAlgorithm = algorithmIdentifier(OID_SHA256_WITH_RSA);
        byte[] extensions = extensions(subjectKeyId, dnsNames, ips);

        byte[] tbsCertificate = Der.sequence(
                Der.contextExplicit(0, Der.integer(2)),   // version = v3
                Der.integer(randomSerial()),
                signatureAlgorithm,
                name,                                     // issuer
                Der.sequence(Der.time(notBefore), Der.time(notAfter)),
                name,                                     // subject（自签：与 issuer 相同）
                subjectPublicKeyInfo,
                Der.contextExplicit(3, extensions));

        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(keyPair.getPrivate());
        signer.update(tbsCertificate);
        byte[] signature = signer.sign();

        byte[] der = Der.sequence(tbsCertificate, signatureAlgorithm, Der.bitString(signature, 0));
        X509Certificate certificate = parse(der);
        // 自检：平台自己的解析器读得回来、签名验得过，才算这张 DER 是对的。
        // 放在生成路径里而不是测试里，是因为手机上出问题的表现只会是「TLS 握手失败」，
        // 到那时候已经离现场太远了。
        certificate.verify(keyPair.getPublic());
        return new CertBundle(der, certificate, keyPair.getPrivate(), true);
    }

    /**
     * 默认形状的证书：CN=deepseek-chat-host，SAN = localhost + 127.0.0.1 + 本机所有非回环 IPv4。
     *
     * @return 证书与私钥（created = true）
     * @throws GeneralSecurityException 生成失败
     */
    public static CertBundle generateDefault() throws GeneralSecurityException {
        List<String> dnsNames = new ArrayList<String>();
        dnsNames.add("localhost");
        List<String> ips = defaultIps();
        return generate(DEFAULT_COMMON_NAME, dnsNames, ips, DEFAULT_VALID_DAYS, DEFAULT_KEY_BITS);
    }

    /**
     * SAN 里默认要写的 IP：回环 + 本机所有非回环 IPv4（手机连局域网靠它）。
     *
     * 为什么不写主机名：Android 上 InetAddress.getLocalHost() 常返回 localhost 或抛异常，
     * 拿不到真实主机名；而客户端本来就按 IP 访问。
     *
     * @return 去重后的 IP 文本列表，127.0.0.1 永远在第一位
     */
    public static List<String> defaultIps() {
        LinkedHashSet<String> ips = new LinkedHashSet<String>();
        ips.add("127.0.0.1");
        ips.addAll(localIpv4Addresses());
        return new ArrayList<String>(ips);
    }

    /**
     * 枚举本机非回环 IPv4 地址（拿不到就返回空表，绝不抛）。
     *
     * @return 形如 192.168.1.5 的地址，按枚举顺序
     */
    public static List<String> localIpv4Addresses() {
        List<String> out = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) return out;
            while (interfaces.hasMoreElements()) {
                NetworkInterface nic = interfaces.nextElement();
                Enumeration<InetAddress> addresses = nic.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (!(address instanceof Inet4Address)) continue;
                    if (address.isLoopbackAddress() || address.isLinkLocalAddress()) continue;
                    out.add(address.getHostAddress());
                }
            }
        } catch (Exception ignored) {
            // 权限/驱动异常时按「只有一个回环地址」处理，不阻断证书生成
        }
        Collections.sort(out);
        return out;
    }

    // ── 落盘与读取 ─────────────────────────────────────────────────────────

    /**
     * 读目录里的证书；没有（或不完整/已损坏）就生成一份并落盘。
     *
     * 损坏的处理：把坏文件改名成 *.broken-&lt;时间戳&gt; 留证，再重新生成 —— 主机不能因为
     * 一个坏文件永远起不来。但重新生成会换掉指纹，所以调用方要拿 status 里的 fingerprint
     * 与上次存下来的值比对，不一致就提示「已配对设备需要重新配对」。
     *
     * @param dir        证书目录（不存在会创建）
     * @param commonName 主题 CN（仅在需要新生成时使用）
     * @param validDays  有效期天数（仅在需要新生成时使用）
     * @param keyBits    RSA 位数（仅在需要新生成时使用）
     * @return 证书与私钥；created 表示这次是不是新生成的
     * @throws IOException              目录建不出来、写盘失败
     * @throws GeneralSecurityException 生成或解析失败
     */
    public static CertBundle loadOrCreate(File dir, String commonName, int validDays, int keyBits)
            throws IOException, GeneralSecurityException {
        File certFile = new File(dir, CERT_FILE);
        File keyFile = new File(dir, KEY_FILE);
        if (certFile.isFile() && keyFile.isFile()) {
            try {
                return load(certFile, keyFile);
            } catch (Exception broken) {
                archive(certFile);
                archive(keyFile);
            }
        }
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建证书目录：" + dir);
        }
        List<String> dnsNames = new ArrayList<String>();
        dnsNames.add("localhost");
        CertBundle bundle = generate(commonName, dnsNames, defaultIps(), validDays, keyBits);
        writeFile(certFile, bundle.certPem);
        writeFile(keyFile, bundle.keyPem);
        restrictToOwner(keyFile);
        return bundle;
    }

    /**
     * 从 PEM 文件读回证书与私钥。
     *
     * @param certFile 证书 PEM
     * @param keyFile  私钥 PEM（PKCS#8）
     * @return 证书与私钥（created = false）
     * @throws IOException              读文件失败
     * @throws GeneralSecurityException 解析失败
     */
    public static CertBundle load(File certFile, File keyFile) throws IOException, GeneralSecurityException {
        byte[] certDer = pemToDer(new String(readAll(certFile), StandardCharsets.UTF_8), "CERTIFICATE");
        X509Certificate certificate = parse(certDer);
        byte[] privateKeyDer = pemToDer(new String(readAll(keyFile), StandardCharsets.UTF_8), "PRIVATE KEY");
        PrivateKey privateKey = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(privateKeyDer));
        return new CertBundle(certDer, certificate, privateKey, false);
    }

    /**
     * 证书 DER → 规范指纹（64 位小写十六进制）。
     *
     * 这是全仓指纹口径的唯一实现（手机侧）；电脑侧是 sync-server/cert-fingerprint.mjs。
     * 两边的算法与格式必须逐字节一致，否则「永远差一位」。
     *
     * @param der 证书 DER
     * @return 64 位小写十六进制
     */
    public static String fingerprintOf(byte[] der) {
        return toHex(sha256(der));
    }

    /**
     * 把 DER 解析成证书对象（用平台的 CertificateFactory）。
     *
     * @param der 证书 DER
     * @return X509Certificate
     * @throws GeneralSecurityException 不是合法 X.509 时
     */
    public static X509Certificate parse(byte[] der) throws GeneralSecurityException {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        return (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(der));
    }

    /**
     * DER → PEM。
     *
     * @param der  二进制
     * @param type PEM 标签（CERTIFICATE / PRIVATE KEY）
     * @return PEM 全文，以换行结尾
     */
    public static String toPem(byte[] der, String type) {
        String body = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }

    /**
     * PEM → DER。只认第一个 BEGIN/END 块，忽略块外的任何说明文字。
     *
     * @param pem  PEM 全文
     * @param type PEM 标签
     * @return DER
     * @throws IOException 找不到对应块时
     */
    public static byte[] pemToDer(String pem, String type) throws IOException {
        String begin = "-----BEGIN " + type + "-----";
        String end = "-----END " + type + "-----";
        int from = pem.indexOf(begin);
        if (from < 0) throw new IOException("PEM 里没有 " + begin);
        int to = pem.indexOf(end, from + begin.length());
        if (to < 0) throw new IOException("PEM 里没有 " + end);
        String body = pem.substring(from + begin.length(), to);
        try {
            return Base64.getMimeDecoder().decode(body);
        } catch (IllegalArgumentException e) {
            throw new IOException("PEM 内容不是合法 base64：" + e.getMessage());
        }
    }

    // ── X.509 结构拼装 ─────────────────────────────────────────────────────

    /**
     * AlgorithmIdentifier ::= SEQUENCE { OID, NULL }
     *
     * @param oid 算法 OID
     * @return DER
     */
    private static byte[] algorithmIdentifier(String oid) {
        return Der.sequence(Der.oid(oid), Der.nullValue());
    }

    /**
     * Name ::= SEQUENCE OF RelativeDistinguishedName，RDN = SET OF AttributeTypeAndValue。
     * 这里只放一个 CN —— 与电脑版 openssl 的 -subj /CN=... 等价。
     *
     * @param commonName 主题 CN
     * @return DER
     */
    private static byte[] name(String commonName) {
        byte[] attribute = Der.sequence(Der.oid(OID_AT_COMMON_NAME), Der.utf8String(commonName));
        return Der.sequence(Der.set(attribute));
    }

    /**
     * 拼 [3] EXPLICIT 里的 Extensions 序列。
     *
     * @param subjectKeyId SKI/AKI 共用的键标识（公钥 DER 的 SHA-1）
     * @param dnsNames     SAN 的 DNS 名
     * @param ips          SAN 的 IP 字面量
     * @return Extensions 的 DER（SEQUENCE OF Extension）
     */
    private static byte[] extensions(byte[] subjectKeyId, List<String> dnsNames, List<String> ips) {
        byte[] subjectAltName = subjectAltName(dnsNames, ips);
        if (subjectAltName.length == 0) {
            return Der.sequence(
                    extension(OID_BASIC_CONSTRAINTS, true, Der.sequence(Der.booleanValue(true))),
                    extension(OID_KEY_USAGE, true, Der.bitString(KEY_USAGE_BITS, 1)),
                    extension(OID_SUBJECT_KEY_IDENTIFIER, false, Der.octetString(subjectKeyId)),
                    extension(OID_AUTHORITY_KEY_IDENTIFIER, false,
                            Der.sequence(Der.contextPrimitive(0, subjectKeyId))));
        }
        return Der.sequence(
                extension(OID_BASIC_CONSTRAINTS, true, Der.sequence(Der.booleanValue(true))),
                extension(OID_KEY_USAGE, true, Der.bitString(KEY_USAGE_BITS, 1)),
                extension(OID_SUBJECT_KEY_IDENTIFIER, false, Der.octetString(subjectKeyId)),
                extension(OID_AUTHORITY_KEY_IDENTIFIER, false,
                        Der.sequence(Der.contextPrimitive(0, subjectKeyId))),
                extension(OID_SUBJECT_ALT_NAME, false, subjectAltName));
    }

    /**
     * Extension ::= SEQUENCE { extnID OID, critical BOOLEAN DEFAULT FALSE, extnValue OCTET STRING }
     *
     * @param oid      扩展 OID
     * @param critical 是否关键扩展
     * @param value    扩展值本身的 DER（外面再包一层 OCTET STRING）
     * @return DER
     */
    private static byte[] extension(String oid, boolean critical, byte[] value) {
        return Der.sequence(
                Der.oid(oid),
                Der.booleanValue(critical),
                Der.octetString(value));
    }

    /**
     * subjectAltName ::= SEQUENCE OF GeneralName。
     * dNSName [2] IMPLICIT IA5String、iPAddress [7] IMPLICIT OCTET STRING（4 或 16 字节）。
     *
     * @param dnsNames DNS 名（纯 ASCII，非法字符直接跳过而不是生成一张坏证书）
     * @param ips      IP 字面量
     * @return DER；没有任何可用条目时返回空数组（调用方据此跳过该扩展）
     */
    private static byte[] subjectAltName(List<String> dnsNames, List<String> ips) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (dnsNames != null) {
            for (String name : dnsNames) {
                if (name == null || name.trim().isEmpty()) continue;
                byte[] raw = name.trim().getBytes(StandardCharsets.US_ASCII);
                byte[] encoded = Der.contextPrimitive(2, raw);
                body.write(encoded, 0, encoded.length);
            }
        }
        if (ips != null) {
            for (String ip : ips) {
                byte[] raw = ipBytes(ip);
                if (raw == null) continue;
                byte[] encoded = Der.contextPrimitive(7, raw);
                body.write(encoded, 0, encoded.length);
            }
        }
        if (body.size() == 0) return new byte[0];
        return Der.tlv(Der.TAG_SEQUENCE, body.toByteArray());
    }

    /**
     * IP 字面量 → 4 或 16 字节。手写解析而不是 InetAddress.getByName：后者对不认识的文本
     * 会去做 DNS 查询，而这里只应该接受字面量。
     *
     * @param ip 文本
     * @return 4 字节（IPv4）/ 16 字节（IPv6）；不是字面量时返回 null
     */
    private static byte[] ipBytes(String ip) {
        if (ip == null) return null;
        String text = ip.trim();
        if (text.indexOf(':') >= 0) {
            // IPv6：只处理回环与「已经是缩短写法但可由平台解析」的情况
            try {
                InetAddress address = InetAddress.getByName(text);
                if (address instanceof Inet6Address) return address.getAddress();
            } catch (Exception ignored) {
                return null;
            }
            return null;
        }
        String[] parts = text.split("\\.");
        if (parts.length != 4) return null;
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            int value;
            try {
                value = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return null;
            }
            if (value < 0 || value > 255) return null;
            out[i] = (byte) value;
        }
        return out;
    }

    /**
     * SAN 的人类可读写法（只用于状态展示，格式与电脑版 gen-cert.mjs 的日志一致）。
     *
     * 刻意从**证书本身**读回来，而不是把入参再记一遍：这样「刚生成的」与「从磁盘读回的」
     * 两条路径显示的是同一个东西 —— 后者根本没有入参（见 load）。
     *
     * @param certificate 已解析的证书
     * @return 例如 DNS:localhost,IP:127.0.0.1；没有 SAN 扩展时为空串
     */
    private static String describeSan(X509Certificate certificate) {
        StringBuilder sb = new StringBuilder();
        try {
            java.util.Collection<List<?>> names = certificate.getSubjectAlternativeNames();
            if (names == null) return "";
            for (List<?> entry : names) {
                if (entry == null || entry.size() < 2) continue;
                Object type = entry.get(0);
                Object value = entry.get(1);
                if (!(type instanceof Integer) || value == null) continue;
                int kind = ((Integer) type).intValue();
                if (sb.length() > 0) sb.append(',');
                if (kind == 2) {
                    sb.append("DNS:").append(value);
                } else if (kind == 7) {
                    sb.append("IP:").append(value);
                } else {
                    sb.append("type").append(kind).append(':').append(value);
                }
            }
        } catch (Exception ignored) {
            // 解析不出 SAN 只是状态展示难看，不影响证书本身能用
        }
        return sb.toString();
    }

    /**
     * 随机序列号：16 字节，最高位清零、最低位强制为 1（不会出现 0 或负数）。
     *
     * @return 序列号的大端字节
     */
    private static byte[] randomSerial() {
        byte[] serial = new byte[16];
        new SecureRandom().nextBytes(serial);
        serial[0] = (byte) ((serial[0] & 0x7F) | 0x01);
        return serial;
    }

    // ── 小工具 ─────────────────────────────────────────────────────────────

    /**
     * 读整个文件。
     *
     * @param file 文件
     * @return 字节
     * @throws IOException 读失败
     */
    static byte[] readAll(File file) throws IOException {
        InputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(1024L, file.length()));
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            return out.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // 读完就没用了，关不掉也不算错
            }
        }
    }

    /**
     * 写文件（覆盖）。
     *
     * @param file    目标
     * @param content 文本（UTF-8）
     * @throws IOException 写失败
     */
    static void writeFile(File file, String content) throws IOException {
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
                // 同上
            }
        }
    }

    /**
     * 把权限收窄到「只有属主可读写」。Android 上应用私有目录本来就隔离，这一步是纵深防御；
     * 桌面（host-cert-check 跑的地方）上则真的有区别。
     *
     * @param file 目标文件
     */
    static void restrictToOwner(File file) {
        file.setReadable(false, false);
        file.setWritable(false, false);
        file.setReadable(true, true);
        file.setWritable(true, true);
    }

    /**
     * 把坏掉的证书/私钥改名留证（改不了就算了，不能因此卡住启动）。
     *
     * @param file 坏文件
     */
    private static void archive(File file) {
        if (!file.isFile()) return;
        File target = new File(file.getParentFile(), file.getName() + ".broken-" + System.currentTimeMillis());
        if (!file.renameTo(target)) {
            file.delete();
        }
    }

    /**
     * SHA-256。
     *
     * @param data 输入
     * @return 32 字节摘要
     */
    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("平台缺少 SHA-256", e);
        }
    }

    /**
     * SHA-1（只用于 SubjectKeyIdentifier，不是安全用途）。
     *
     * @param data 输入
     * @return 20 字节摘要
     */
    static byte[] sha1(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("平台缺少 SHA-1", e);
        }
    }

    /**
     * 字节 → 小写十六进制（无分隔符）。
     *
     * @param data 输入
     * @return 2×长度 的小写十六进制串
     */
    static String toHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(Character.forDigit((b >> 4) & 0x0F, 16));
            sb.append(Character.forDigit(b & 0x0F, 16));
        }
        return sb.toString();
    }

    /**
     * 仅供调试：把秒级毫秒数格式化成便于人读的 UTC 文本。
     *
     * @param millis UTC 毫秒
     * @return 例如 2026-11-20T14:06:39Z
     */
    public static String isoTime(long millis) {
        java.text.SimpleDateFormat format =
                new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        format.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return format.format(new java.util.Date(millis));
    }
}
