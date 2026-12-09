package ds.app.host;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 配对串（二维码内容）的组装：**手机端唯一负责这件事的地方**。
 *
 * 与电脑版的对应关系
 * ================
 * 逐函数对应 sync-server/pair-uri.mjs（那是全仓的规范实现，改了那边要同步改这里）：
 *   localCandidates ↔ localAddressCandidates（过滤虚拟网卡、按 192.168 > 10 > 172.16-31 排序）
 *   normalizeHost   ↔ normalizePairHost
 *   resolve         ↔ resolvePairTarget
 *   requireTls      ↔ requirePairTls
 *   buildUri        ↔ buildPairUri
 *
 * 为什么手机也要自己拼串
 * ====================
 * 串里必须有「对方能连到的那个地址」。手机监听在 0.0.0.0 时，只有它自己知道本机有哪些
 * IPv4（电脑上的页面永远只知道回环地址）。所以 /api/group/{create,invite} 的 pair 对象
 * 由手机拼，电脑只管画二维码 —— 与电脑版的分工一模一样。
 *
 * 格式（v1）：
 *   deepseek-sync://pair?v=1&h=&lt;host[:port]&gt;&c=&lt;8位码&gt;[&f=&lt;64hex&gt;][&x=&lt;unix秒&gt;]
 *
 * 线程安全：无状态静态方法。
 */
public final class PairTarget {

    /** scheme 名（去掉冒号）。 */
    public static final String SCHEME = "deepseek-sync";

    /** scheme 后面的主体；判断「是不是本应用的码」就靠它。 */
    public static final String HOST = "pair";

    /** 协议版本。 */
    public static final String VERSION = "1";

    /** h 里省略端口时的默认端口（与电脑版一致；手机总是显式给 8788，用不到这个）。 */
    public static final int DEFAULT_PORT = 7788;

    /** 配对码格式（8 位；大小写都收，服务端 join 也这么收）。 */
    private static final java.util.regex.Pattern CODE_PATTERN =
            java.util.regex.Pattern.compile("^[A-HJ-NP-Z2-9]{8}$");

    /** h 的合法形态：主机名/IPv4 + 可选端口（v1 不支持 IPv6 字面量，方括号被模式排除）。 */
    private static final java.util.regex.Pattern HOST_PATTERN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9.-]+(:\\d{1,5})?$");

    /**
     * 虚拟网卡的 MAC 前缀（小写、去分隔符）。
     * 「第一个非回环 IPv4」在某些机器上会把二维码指到虚拟网卡上，而二维码不可点选、只能重扫，
     * 选错的代价是用户拿着手机反复试 —— 所以主动过滤。
     */
    private static final String[] VIRTUAL_MAC_PREFIXES =
            {"0a0027", "080027", "005056", "000c29", "000569", "00155d"};

    /** 回环监听地址（0.0.0.0 / :: 不算回环）。 */
    private static final Set<String> LOOPBACK_LISTEN = new HashSet<String>(
            Arrays.asList("127.0.0.1", "localhost", "[::1]", "::1"));

    /** 通配监听地址。 */
    private static final Set<String> WILDCARD_LISTEN = new HashSet<String>(
            Arrays.asList("0.0.0.0", "::", "", "*"));

    private PairTarget() {
    }

    /**
     * 本机「可能被对方连到」的 IPv4 地址，带优先级。
     *
     * 过滤：回环、169.254/16（APIPA）、127/8、虚拟网卡 MAC。
     * 排序：192.168.* &gt; 10.* &gt; 172.16-31.* &gt; 其它；同一档按网卡枚举顺序（稳定排序）。
     *
     * @return 已排序的 {address, iface, rank}；一个都没有时是空表
     */
    public static List<Map<String, Object>> localCandidates() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) return out;
            while (interfaces.hasMoreElements()) {
                NetworkInterface nic = interfaces.nextElement();
                String mac = macOf(nic);
                Enumeration<InetAddress> addresses = nic.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (!(address instanceof Inet4Address)) continue;
                    if (address.isLoopbackAddress() || address.isLinkLocalAddress()) continue;
                    String text = address.getHostAddress();
                    if (text.startsWith("169.254.") || text.startsWith("127.")) continue;
                    if (isVirtualMac(mac)) continue;
                    Map<String, Object> item = new LinkedHashMap<String, Object>();
                    item.put("address", text);
                    item.put("iface", nic.getName());
                    item.put("rank", Integer.valueOf(rank(text)));
                    out.add(item);
                }
            }
        } catch (Exception ignored) {
            // 权限/驱动异常时按「一个候选都没有」处理（resolve 会报 no-address），不抛给调用方
            return out;
        }
        // 稳定排序：Collections.sort 是稳定的，同档次保持网卡枚举顺序（≈ 网卡序号）
        Collections.sort(out, new java.util.Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                return Integer.compare(Json.integer(a, "rank").intValue(), Json.integer(b, "rank").intValue());
            }
        });
        return out;
    }

    /**
     * 把「主机[:端口]」收敛成 h 字段的规范写法（去空白、小写；省端口时补回默认端口）。
     *
     * @param raw          原始写法（允许完整 URL，如 https://nas.local:7789）
     * @param fallbackPort 省略端口时用的端口
     * @return 长度为 2 的数组 {host, port}；不合法 null
     */
    public static String[] normalizeHost(String raw, int fallbackPort) {
        if (raw == null) return null;
        String value = raw.trim();
        if (value.isEmpty()) return null;
        java.util.regex.Matcher url = java.util.regex.Pattern
                .compile("^https?://([^/?#]+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(value);
        if (url.find()) value = url.group(1);
        value = value.toLowerCase();
        if (!HOST_PATTERN.matcher(value).matches()) return null;
        int colon = value.indexOf(':');
        String host = colon >= 0 ? value.substring(0, colon) : value;
        if (host.isEmpty()) return null;
        int port = fallbackPort;
        if (colon >= 0) {
            try {
                port = Integer.parseInt(value.substring(colon + 1));
            } catch (NumberFormatException bad) {
                return null;
            }
        }
        if (port <= 0 || port > 65535) return null;
        return new String[]{host, String.valueOf(port)};
    }

    /**
     * 这次该往二维码里放哪个地址（等价于电脑版 resolvePairTarget）。
     *
     * 规则：
     *   1. 给了 publicHost → 一律用它，并且认为「可达」
     *   2. 没给且监听在回环 → 不可达（reason=loopback）
     *   3. 监听在某个具体地址 → 用它
     *   4. 监听在 0.0.0.0 / :: → 枚举网卡取第一名；一个都没有 → 不可达（reason=no-address）
     *
     * @param listenHost 实际监听地址（bindAddress）
     * @param port       实际端口
     * @param publicHost 显式指定的对外地址（空串 = 没给）
     * @return {host, reachable, reason, candidates}
     */
    public static Map<String, Object> resolve(String listenHost, int port, String publicHost) {
        String listen = listenHost == null ? "" : listenHost.trim().toLowerCase();
        String[] explicit = normalizeHost(publicHost == null ? "" : publicHost, port);
        if (explicit != null) {
            String host = explicit[0] + ":" + explicit[1];
            return target(host, true, null, Collections.singletonList((Object) host));
        }
        List<Map<String, Object>> addresses = localCandidates();
        List<Object> candidates = new ArrayList<Object>(addresses.size());
        for (Map<String, Object> item : addresses) {
            candidates.add(Json.string(item, "address") + ":" + port);
        }
        if (LOOPBACK_LISTEN.contains(listen)) {
            return target(null, false, "loopback", new ArrayList<Object>());
        }
        boolean wildcard = WILDCARD_LISTEN.contains(listen);
        if (!wildcard && isIpv4Literal(listen)) {
            String host = listen + ":" + port;
            return target(host, true, null, Collections.singletonList((Object) host));
        }
        if (candidates.isEmpty()) {
            return target(null, false, "no-address", new ArrayList<Object>());
        }
        return target((String) candidates.get(0), true, null, candidates);
    }

    /**
     * 在选好的地址上再加一道「服务端得有 TLS」的闸：没有证书指纹时一律不可达。
     *
     * @param target         {@link #resolve} 的结果
     * @param hasFingerprint 服务端当前有没有证书指纹
     * @return 可能被替换成不可达的目标
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> requireTls(Map<String, Object> target, boolean hasFingerprint) {
        Boolean reachable = Json.bool(target, "reachable");
        if (hasFingerprint || reachable == null || !reachable.booleanValue()) return target;
        return target(null, false, "no-tls", new ArrayList<Object>());
    }

    /**
     * 建组/生成配对码响应里的 pair 字段（与电脑版 pairPayload 逐字段一致）。
     *
     * @param code        本次配对的明文码
     * @param expiresAt   过期时间（毫秒）
     * @param listenHost  本机监听地址
     * @param port        本机端口
     * @param publicHost  显式对外地址（空串 = 没给）
     * @param fingerprint 证书指纹（null = 无 TLS）
     * @return {uri, host, reachable, reason, candidates}
     */
    public static Map<String, Object> pairPayload(String code, long expiresAt, String listenHost, int port,
                                                  String publicHost, String fingerprint) {
        Map<String, Object> target = requireTls(resolve(listenHost, port, publicHost), fingerprint != null);
        String uri = null;
        Boolean reachable = Json.bool(target, "reachable");
        String host = Json.string(target, "host");
        if (reachable != null && reachable.booleanValue() && host != null) {
            uri = buildUri(host, code, fingerprint, Long.valueOf(expiresAt));
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("uri", uri);
        out.put("host", host);
        out.put("reachable", Boolean.valueOf(reachable != null && reachable.booleanValue()));
        out.put("reason", target.get("reason"));
        out.put("candidates", target.get("candidates"));
        return out;
    }

    /**
     * 组装配对串。
     *
     * @param host        host:port（一般直接来自 {@link #resolve} 的 host）
     * @param code        8 位配对码明文
     * @param fingerprint 证书指纹（null/空串 = 明文服务，串里不带 f）
     * @param expiresAt   过期时间（毫秒）；null 时不带 x
     * @return deepseek-sync://pair?v=1&amp;h=…&amp;c=…[&amp;f=…][&amp;x=…]
     * @throws IllegalArgumentException host / code / 指纹 / 过期时间不合法
     *     （这些都是服务端自己的值，错了要当场炸，不能悄悄给一张坏码）
     */
    public static String buildUri(String host, String code, String fingerprint, Long expiresAt) {
        String[] target = normalizeHost(host, DEFAULT_PORT);
        if (target == null) throw new IllegalArgumentException("配对串的 host 不合法：" + host);
        String normalizedCode = code == null ? "" : code.trim().toUpperCase();
        if (!CODE_PATTERN.matcher(normalizedCode).matches()) {
            throw new IllegalArgumentException("配对串的 code 不合法：" + code);
        }
        StringBuilder sb = new StringBuilder(128);
        sb.append(SCHEME).append("://").append(HOST).append('?');
        sb.append("v=").append(VERSION);
        sb.append("&h=").append(target[0]).append(':').append(target[1]);
        sb.append("&c=").append(normalizedCode);
        if (fingerprint != null && !fingerprint.isEmpty()) {
            String normalized = normalizeFingerprint(fingerprint);
            if (normalized.isEmpty()) {
                throw new IllegalArgumentException("配对串的证书指纹不合法：" + fingerprint);
            }
            sb.append("&f=").append(normalized);
        }
        if (expiresAt != null) {
            long seconds = expiresAt.longValue() / 1000L;
            if (seconds <= 0) throw new IllegalArgumentException("配对串的过期时间不合法：" + expiresAt);
            sb.append("&x=").append(seconds);
        }
        return sb.toString();
    }

    // ── 内部小工具 ─────────────────────────────────────────────────────────

    /**
     * 组装 resolve 的返回值（字段顺序与电脑版一致）。
     *
     * @param host       选中的 host:port（不可达时 null）
     * @param reachable  是否可达
     * @param reason     不可达原因
     * @param candidates 其它候选（host:port）
     * @return {host, reachable, reason, candidates}
     */
    private static Map<String, Object> target(String host, boolean reachable, String reason, List<Object> candidates) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("host", host);
        out.put("reachable", Boolean.valueOf(reachable));
        out.put("reason", reason);
        out.put("candidates", candidates);
        return out;
    }

    /**
     * 地址优先级：192.168 &gt; 10 &gt; 172.16-31 &gt; 其它。
     *
     * @param address IPv4 文本
     * @return 0..3
     */
    private static int rank(String address) {
        if (address.startsWith("192.168.")) return 0;
        if (address.startsWith("10.")) return 1;
        if (address.startsWith("172.")) {
            int start = 4;
            int end = address.indexOf('.', start);
            if (end > start) {
                try {
                    int second = Integer.parseInt(address.substring(start, end));
                    if (second >= 16 && second <= 31) return 2;
                } catch (NumberFormatException ignored) {
                    // 不是数字就当普通地址（rank 3）
                }
            }
        }
        return 3;
    }

    /**
     * 网卡 MAC（小写、去分隔符）；拿不到时空串。
     *
     * @param nic 网卡
     * @return 形如 0a0027xxxxxx 的 12 位十六进制，或空串
     */
    private static String macOf(NetworkInterface nic) {
        try {
            byte[] raw = nic.getHardwareAddress();
            if (raw == null || raw.length == 0) return "";
            StringBuilder sb = new StringBuilder(raw.length * 2);
            for (byte b : raw) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    /**
     * 是不是虚拟网卡（按 MAC 前缀判）。
     *
     * @param mac 小写 MAC；空串视为不虚拟
     * @return true = VirtualBox / VMware / Hyper-V
     */
    private static boolean isVirtualMac(String mac) {
        if (mac == null || mac.isEmpty()) return false;
        for (String prefix : VIRTUAL_MAC_PREFIXES) {
            if (mac.startsWith(prefix)) return true;
        }
        return false;
    }

    /**
     * 文本是不是严格的 IPv4 字面量（与 pair-uri.mjs 的 /^[0-9.]+$/ 等价，但要求点分四段）。
     *
     * @param text 地址文本
     * @return true = 像 IPv4
     */
    private static boolean isIpv4Literal(String text) {
        if (text == null || text.isEmpty()) return false;
        if (!text.matches("^[0-9.]+$")) return false;
        String[] parts = text.split("\\.");
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return false;
        }
        return true;
    }

    /**
     * 指纹收敛成规范格式（64 位小写十六进制）；不合法返回空串。
     *
     * @param value 任意写法（大小写、冒号分组都收）
     * @return 规范指纹或空串
     */
    public static String normalizeFingerprint(String value) {
        if (value == null) return "";
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (hex) sb.append(Character.toLowerCase(c));
        }
        String compact = sb.toString();
        return compact.length() == 64 ? compact : "";
    }
}
