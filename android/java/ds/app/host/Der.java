package ds.app.host;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 极简 DER（ASN.1 Distinguished Encoding Rules）写入器。
 *
 * 为什么要自己写
 * ==============
 * 生成 X.509 证书本来该用 JDK 的 sun.security.x509（X509CertInfo / CertificateExtensions），
 * 但那份实现不在 android.jar 里 —— 本应用以 android.jar 作 bootclasspath 编译，写
 * sun.security.* 的代码在设备上会直接 NoClassDefFoundError。第三个选择是 BouncyCastle
 * （bcpkix-jdk15on + bcprov ≈ 4 MB，d8 后 dex 还要再涨），为了「一张自签证书」不值当。
 * 所以这里只保留 X.509 需要的那几个 ASN.1 类型，约 150 行，无任何依赖。
 *
 * 这里只做「编码」。解码（把生成的 DER 读回来校验）用平台的
 * CertificateFactory，见 SelfSignedCert#parse —— 两件事分开，谁出错一目了然。
 *
 * 覆盖范围：TLV（tag/length/value）、INTEGER、BIT STRING、OCTET STRING、OID、
 * UTF8String、IA5String、BOOLEAN、NULL、SEQUENCE/SET、上下文专用标签、UTCTime/
 * GeneralizedTime。够 X.509 v3 用，别的（例如 SET OF 排序）没实现也不打算实现。
 *
 * 注意：本类不抛受检异常。写入器只有「长度算错」这一类内部 bug，用
 * IllegalStateException / IllegalArgumentException 表达即可。
 */
final class Der {

    /** ASN.1 标签（低 5 位是编号，高 3 位是类别/构造标志，这里只用通用类别的单字节 tag）。 */
    static final int TAG_BOOLEAN = 0x01;
    static final int TAG_INTEGER = 0x02;
    static final int TAG_BIT_STRING = 0x03;
    static final int TAG_OCTET_STRING = 0x04;
    static final int TAG_NULL = 0x05;
    static final int TAG_OID = 0x06;
    static final int TAG_UTF8_STRING = 0x0C;
    static final int TAG_SEQUENCE = 0x30;
    static final int TAG_SET = 0x31;
    static final int TAG_IA5_STRING = 0x16;
    static final int TAG_UTC_TIME = 0x17;
    static final int TAG_GENERALIZED_TIME = 0x18;

    /** 上下文专用标签的构造位（[0] EXPLICIT 之类）。 */
    private static final int CONTEXT_CONSTRUCTED = 0xA0;

    /** 上下文专用标签的原始位（[2] IMPLICIT IA5String 之类）。 */
    private static final int CONTEXT_PRIMITIVE = 0x80;

    private Der() {
    }

    // ── 基础 TLV ───────────────────────────────────────────────────────────

    /**
     * 编一个 TLV。
     *
     * @param tag   单字节标签
     * @param value 内容字节（不含 tag/length）
     * @return 完整 TLV
     */
    static byte[] tlv(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(value.length + 6);
        out.write(tag);
        writeLength(out, value.length);
        out.write(value, 0, value.length);
        return out.toByteArray();
    }

    /**
     * 写 DER 的长度字段。
     *
     * @param out 目标
     * @param len 内容长度（必须 ≥ 0）
     */
    static void writeLength(ByteArrayOutputStream out, int len) {
        if (len < 0) throw new IllegalArgumentException("长度不能为负：" + len);
        if (len < 0x80) {
            out.write(len);
            return;
        }
        int bytes = 0;
        int tmp = len;
        while (tmp > 0) {
            bytes++;
            tmp >>>= 8;
        }
        out.write(0x80 | bytes);
        for (int i = bytes - 1; i >= 0; i--) {
            out.write((len >>> (8 * i)) & 0xFF);
        }
    }

    /**
     * 拼接若干段字节。
     *
     * @param parts 各段
     * @return 拼接结果
     */
    static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] part : parts) total += part.length;
        byte[] out = new byte[total];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }

    /** SEQUENCE { ...items } */
    static byte[] sequence(byte[]... items) {
        return tlv(TAG_SEQUENCE, concat(items));
    }

    /** SET { ...items }（RDN 只有一个元素，不做 DER 的 SET OF 排序） */
    static byte[] set(byte[]... items) {
        return tlv(TAG_SET, concat(items));
    }

    // ── 基本类型 ───────────────────────────────────────────────────────────

    /**
     * INTEGER：按 DER 规则去前导零，最高位为 1 时补一个 0x00 表示正数。
     *
     * @param magnitude 大端字节（可以带前导零，会被去掉）
     * @return INTEGER 的完整 TLV
     */
    static byte[] integer(byte[] magnitude) {
        if (magnitude.length == 0) throw new IllegalArgumentException("INTEGER 不能为空");
        int start = 0;
        while (start < magnitude.length - 1 && magnitude[start] == 0) start++;
        int len = magnitude.length - start;
        boolean pad = magnitude[start] < 0;
        byte[] body = new byte[len + (pad ? 1 : 0)];
        System.arraycopy(magnitude, start, body, pad ? 1 : 0, len);
        return tlv(TAG_INTEGER, body);
    }

    /**
     * INTEGER（小整数场景：版本号、布尔替身之类）。
     *
     * @param value 非负整数
     * @return INTEGER 的完整 TLV
     */
    static byte[] integer(long value) {
        if (value < 0) throw new IllegalArgumentException("只支持非负整数：" + value);
        if (value == 0) return tlv(TAG_INTEGER, new byte[]{0});
        int bytes = 0;
        long tmp = value;
        while (tmp > 0) {
            bytes++;
            tmp >>>= 8;
        }
        byte[] body = new byte[bytes];
        for (int i = 0; i < bytes; i++) {
            body[i] = (byte) ((value >>> (8 * (bytes - 1 - i))) & 0xFF);
        }
        return integer(body);
    }

    /** BOOLEAN */
    static byte[] booleanValue(boolean value) {
        return tlv(TAG_BOOLEAN, new byte[]{(byte) (value ? 0xFF : 0x00)});
    }

    /** NULL（AlgorithmIdentifier 的参数位） */
    static byte[] nullValue() {
        return tlv(TAG_NULL, new byte[0]);
    }

    /** OCTET STRING */
    static byte[] octetString(byte[] value) {
        return tlv(TAG_OCTET_STRING, value);
    }

    /**
     * BIT STRING。
     *
     * @param value      位串内容（不含「空位数」字节）
     * @param unusedBits 最后一个字节里未使用的位数（0–7）
     * @return BIT STRING 的完整 TLV
     */
    static byte[] bitString(byte[] value, int unusedBits) {
        if (unusedBits < 0 || unusedBits > 7) throw new IllegalArgumentException("unusedBits 越界：" + unusedBits);
        byte[] body = new byte[value.length + 1];
        body[0] = (byte) unusedBits;
        System.arraycopy(value, 0, body, 1, value.length);
        return tlv(TAG_BIT_STRING, body);
    }

    /**
     * OBJECT IDENTIFIER。第一段与第二段合并成一个 40*a+b 的子标识符。
     *
     * @param dotted 点分写法，例如 "2.5.29.17"
     * @return OID 的完整 TLV
     */
    static byte[] oid(String dotted) {
        String[] parts = dotted.trim().split("\\.");
        if (parts.length < 2) throw new IllegalArgumentException("OID 至少要有两段：" + dotted);
        ByteArrayOutputStream body = new ByteArrayOutputStream(parts.length + 1);
        long first = Long.parseLong(parts[0].trim());
        long second = Long.parseLong(parts[1].trim());
        writeBase128(body, first * 40L + second);
        for (int i = 2; i < parts.length; i++) {
            writeBase128(body, Long.parseLong(parts[i].trim()));
        }
        return tlv(TAG_OID, body.toByteArray());
    }

    /**
     * OID 的子标识符是 base-128 变长编码：每 7 位一组，除最后一组外最高位置 1。
     *
     * @param out   目标
     * @param value 非负值
     */
    private static void writeBase128(ByteArrayOutputStream out, long value) {
        int groups = 1;
        long tmp = value;
        while (tmp > 0x7F) {
            groups++;
            tmp >>>= 7;
        }
        for (int i = groups - 1; i >= 0; i--) {
            int b = (int) ((value >>> (7 * i)) & 0x7F);
            if (i != 0) b |= 0x80;
            out.write(b);
        }
    }

    /** UTF8String */
    static byte[] utf8String(String value) {
        return tlv(TAG_UTF8_STRING, value.getBytes(StandardCharsets.UTF_8));
    }

    /** IA5String（SAN 里的 DNS 名必须是纯 ASCII） */
    static byte[] ia5String(String value) {
        return tlv(TAG_IA5_STRING, value.getBytes(StandardCharsets.US_ASCII));
    }

    // ── 上下文专用标签 ─────────────────────────────────────────────────────

    /**
     * [n] EXPLICIT：外面套一层构造标签，里面还是完整的 TLV。
     * 用于 TBSCertificate 的 version [0] 与 extensions [3]。
     *
     * @param number 标签编号（0–30）
     * @param inner  被包裹的完整 TLV（或若干 TLV 的拼接）
     * @return 带上下文标签的 TLV
     */
    static byte[] contextExplicit(int number, byte[] inner) {
        if (number < 0 || number > 30) throw new IllegalArgumentException("上下文标签编号越界：" + number);
        return tlv(CONTEXT_CONSTRUCTED | number, inner);
    }

    /**
     * [n] IMPLICIT 的原始形式：不带内层 tag 的裸内容。
     * 用于 GeneralName 的 dNSName [2]、iPAddress [7]，以及 AuthorityKeyIdentifier 的 keyIdentifier [0]。
     *
     * @param number 标签编号（0–30）
     * @param value  裸内容
     * @return 带上下文标签的 TLV
     */
    static byte[] contextPrimitive(int number, byte[] value) {
        if (number < 0 || number > 30) throw new IllegalArgumentException("上下文标签编号越界：" + number);
        return tlv(CONTEXT_PRIMITIVE | number, value);
    }

    // ── 时间 ───────────────────────────────────────────────────────────────

    /**
     * 编时间。1950–2049 用 UTCTime（两位年），其余用 GeneralizedTime（四位年）——
     * 这是 RFC 5280 4.1.2.5 的硬要求，混用会被严格实现拒掉。
     *
     * @param millis UTC 毫秒
     * @return 时间类型的完整 TLV
     */
    static byte[] time(long millis) {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US);
        c.setTimeInMillis(millis);
        int year = c.get(Calendar.YEAR);
        int month = c.get(Calendar.MONTH) + 1;
        int day = c.get(Calendar.DAY_OF_MONTH);
        int hour = c.get(Calendar.HOUR_OF_DAY);
        int minute = c.get(Calendar.MINUTE);
        int second = c.get(Calendar.SECOND);
        if (year >= 1950 && year <= 2049) {
            String text = String.format(Locale.US, "%02d%02d%02d%02d%02d%02dZ",
                    year % 100, month, day, hour, minute, second);
            return tlv(TAG_UTC_TIME, text.getBytes(StandardCharsets.US_ASCII));
        }
        String text = String.format(Locale.US, "%04d%02d%02d%02d%02d%02dZ",
                year, month, day, hour, minute, second);
        return tlv(TAG_GENERALIZED_TIME, text.getBytes(StandardCharsets.US_ASCII));
    }
}
