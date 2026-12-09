package ds.app.host;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 组（一台主机 + 若干设备）与配对码：手机端的「谁有资格读这份数据」的唯一出处。
 *
 * 与电脑版的对应关系
 * ================
 *   - 状态文件叫 group.json，**与 sync-server/data/group.json 同结构**（字段名、语义逐一对应）；
 *     放在数据文件旁边，绝不把令牌哈希混进同步记录。
 *   - 设备令牌：32 字符 base64url（24 随机字节），明文只在建组 / 加入时回一次，
 *     服务端只存 SHA-256 十六进制（与电脑版 hashToken 完全同口径）。
 *   - 配对码：8 位、字符集去掉 0/O/1/I 等易混字符（与 pair-uri.mjs 的 PAIR_CODE_ALPHABET
 *     逐字符一致），10 分钟 TTL，一次性（加入成功即作废），服务端只存 hash。
 *   - epoch：建组为 1，换主机 +1；客户端推送时带的 epoch 比它小就 409 epoch_stale。
 *
 * 为什么手机端要自己持有一份组
 * ========================
 * 阶段 2 起手机是数据主机，所以「组」必须由手机裁定：电脑连上来读数据前要先入组拿设备令牌。
 * 令牌与电脑版同构，因此现有客户端（src/services/sync/api.ts）不用改一行就能连手机。
 *
 * 线程安全：可变状态由对象自身的锁保护（synchronized 方法）；落盘在调用线程内完成
 * （组的变更很少，一次几 KB，没必要异步）。
 */
public final class HostGroup {

    /** 组文件名（与电脑版一致）。 */
    public static final String GROUP_FILE = "group.json";

    /** 配对码有效期：10 分钟（与电脑版 INVITE_TTL_MS 一致）。 */
    public static final long INVITE_TTL_MS = 10L * 60L * 1000L;

    /** 配对码字符集：去掉了 0/O/1/I 等易混字符（与 pair-uri.mjs 同一份）。 */
    public static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    /** 配对码位数。 */
    public static final int CODE_LENGTH = 8;

    /** 设备最近出现时间的落盘节流（60 秒，与电脑版 touchDevice 一致）。 */
    private static final long TOUCH_THROTTLE_MS = 60000L;

    /** 组成员。 */
    public static final class Device {

        /** 设备 id（客户端自报，同时是 LWW 撞车时的 tie-break 依据）。 */
        public String id = "";

        /** 显示名。 */
        public String name = "";

        /** 令牌的 SHA-256 十六进制；明文永不落盘。 */
        public String tokenHash = "";

        /** 能否被推举为主机。 */
        public boolean canHost;

        /** 加入时间（毫秒）。 */
        public long joinedAt;

        /** 最近一次出现（毫秒）；从没出现过为 null。 */
        public Long lastSeenAt;
    }

    /** 一次配对码。 */
    public static final class Invite {

        /** 码的 SHA-256 十六进制。 */
        public String codeHash = "";

        /** 过期时间（毫秒）。 */
        public long expiresAt;
    }

    /** 建组结果。 */
    public static final class CreateOutcome {

        /** 设备令牌明文（只在这里出现一次）。 */
        public String token;

        /** 配对码明文。 */
        public String code;

        /** 配对码过期时间。 */
        public long expiresAt;
    }

    /** 加入结果。 */
    public static final class JoinOutcome {

        /** 状态。 */
        public final JoinStatus status;

        /** 设备令牌明文（status == OK 时有效）。 */
        public final String token;

        JoinOutcome(JoinStatus status, String token) {
            this.status = status;
            this.token = token;
        }
    }

    /** 配对码 / 主机变更 / 移除设备的三种结果码。 */
    public enum JoinStatus {
        /** 成功。 */
        OK,
        /** 还没有组。 */
        NO_GROUP,
        /** 缺配对码或 device。 */
        BAD_REQUEST,
        /** 码无效或已过期。 */
        BAD_CODE
    }

    /** 换主机的结果码。 */
    public enum HostStatus {
        /** 成功（或目标本来就是主机）。 */
        OK,
        /** 还没有组。 */
        NO_GROUP,
        /** 目标设备不在组里。 */
        NO_TARGET,
        /** epoch 与当前不一致。 */
        EPOCH_STALE,
        /** 目标设备被标记为不能当主机。 */
        CANNOT_HOST
    }

    /** 移除设备的结果码。 */
    public enum RevokeStatus {
        /** 成功。 */
        OK,
        /** 还没有组。 */
        NO_GROUP,
        /** 目标设备不在组里。 */
        NO_TARGET,
        /** 目标是主机自己。 */
        IS_HOST
    }

    /** 鉴权结果：device 为 null 且 legacy 为 true 表示用的是主口令。 */
    public static final class Auth {

        /** 设备（口令登录时 null）。 */
        public final Device device;

        /** 用的是主口令而不是设备令牌。 */
        public final boolean legacy;

        Auth(Device device, boolean legacy) {
            this.device = device;
            this.legacy = legacy;
        }
    }

    private final File groupFile;

    private final SecureRandom random = new SecureRandom();

    private String groupId;

    private String groupName;

    private long createdAt;

    private String hostDeviceId;

    private int epoch;

    /** 插入顺序即建组/加入顺序（publicGroup 的 devices 数组按它输出）。 */
    private final LinkedHashMap<String, Device> devices = new LinkedHashMap<String, Device>();

    private Invite invite;

    /**
     * @param groupFile 组文件（不存在 = 还没建组）
     */
    public HostGroup(File groupFile) {
        this.groupFile = groupFile;
    }

    /** @return 组文件路径 */
    public File file() {
        return groupFile;
    }

    /**
     * 从磁盘读组信息；坏数据按「没有组」处理，不让主机起不来。
     */
    public synchronized void load() {
        groupId = null;
        groupName = null;
        hostDeviceId = null;
        epoch = 0;
        createdAt = 0L;
        devices.clear();
        invite = null;
        if (!groupFile.isFile()) return;
        Map<String, Object> parsed;
        try {
            parsed = Json.parseObject(readAll(groupFile));
        } catch (IOException unreadable) {
            return;
        }
        if (parsed == null) return;
        String id = Json.string(parsed, "groupId");
        String host = Json.string(parsed, "hostDeviceId");
        Long epochValue = Json.integer(parsed, "epoch");
        Map<String, Object> deviceMap = Json.asObject(parsed.get("devices"));
        if (id == null || host == null || epochValue == null || deviceMap == null) return;
        groupId = id;
        groupName = Json.string(parsed, "groupName");
        hostDeviceId = host;
        epoch = epochValue.intValue();
        Long created = Json.integer(parsed, "createdAt");
        createdAt = created == null ? 0L : created.longValue();
        for (Map.Entry<String, Object> entry : deviceMap.entrySet()) {
            Map<String, Object> raw = Json.asObject(entry.getValue());
            if (raw == null) continue;
            Device device = new Device();
            device.id = entry.getKey();
            String name = Json.string(raw, "name");
            device.name = name == null ? device.id : name;
            String hash = Json.string(raw, "tokenHash");
            device.tokenHash = hash == null ? "" : hash;
            Boolean canHost = Json.bool(raw, "canHost");
            device.canHost = canHost != null && canHost.booleanValue();
            Long joined = Json.integer(raw, "joinedAt");
            device.joinedAt = joined == null ? 0L : joined.longValue();
            device.lastSeenAt = Json.integer(raw, "lastSeenAt");
            devices.put(device.id, device);
        }
        Map<String, Object> storedInvite = Json.asObject(parsed.get("invite"));
        if (storedInvite != null) {
            String codeHash = Json.string(storedInvite, "codeHash");
            Long expiresAt = Json.integer(storedInvite, "expiresAt");
            if (codeHash != null && expiresAt != null) {
                Invite loaded = new Invite();
                loaded.codeHash = codeHash;
                loaded.expiresAt = expiresAt.longValue();
                invite = loaded;
            }
        }
    }

    /** @return 是否已有组 */
    public synchronized boolean exists() {
        return groupId != null;
    }

    /** @return 组 id；没有组时 null */
    public synchronized String groupId() {
        return groupId;
    }

    /** @return 主机设备 id；没有组时 null */
    public synchronized String hostDeviceId() {
        return hostDeviceId;
    }

    /** @return 当前 epoch（没有组时 0）。 */
    public synchronized int epoch() {
        return epoch;
    }

    /** @return 组成员数（没有组时 0）。 */
    public synchronized int deviceCount() {
        return devices.size();
    }

    /**
     * 组的对外视图：绝不包含 tokenHash（与电脑版 publicGroup 逐字段一致）。
     *
     * @return {groupId, groupName, hostDeviceId, epoch, createdAt, devices[]}；没有组时 null
     */
    public synchronized Map<String, Object> publicGroup() {
        if (groupId == null) return null;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("groupId", groupId);
        out.put("groupName", groupName == null ? "" : groupName);
        out.put("hostDeviceId", hostDeviceId);
        out.put("epoch", Integer.valueOf(epoch));
        out.put("createdAt", Long.valueOf(createdAt));
        List<Object> list = new ArrayList<Object>(devices.size());
        for (Device device : devices.values()) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("id", device.id);
            item.put("name", device.name);
            item.put("canHost", Boolean.valueOf(device.canHost));
            item.put("joinedAt", Long.valueOf(device.joinedAt));
            item.put("lastSeenAt", device.lastSeenAt);
            list.add(item);
        }
        out.put("devices", list);
        return out;
    }

    /**
     * 建组：调用方已确认「还没有组」且 device 非空。
     *
     * @param deviceId  主机设备 id（客户端自报）
     * @param name      显示名（可为空，空则用 deviceId）
     * @param groupName 组名（可为空，空则「我的设备」，最长 40 字符）
     * @param canHost   是否允许当主机
     * @param now       当前时间（毫秒）
     * @return 新设备令牌与配对码明文的出处
     */
    public synchronized CreateOutcome create(String deviceId, String name, String groupName,
                                             boolean canHost, long now) {
        CreateOutcome outcome = new CreateOutcome();
        String token = newDeviceToken();
        String code = newInviteCode();
        this.groupId = "grp-" + randomHex(4);
        this.groupName = groupName == null || groupName.isEmpty()
                ? "我的设备" : groupName.substring(0, Math.min(40, groupName.length()));
        this.createdAt = now;
        this.hostDeviceId = deviceId;
        this.epoch = 1;
        devices.clear();
        Device host = new Device();
        host.id = deviceId;
        host.name = name == null || name.isEmpty() ? deviceId : name.substring(0, Math.min(40, name.length()));
        host.tokenHash = hashToken(token);
        host.canHost = canHost;
        host.joinedAt = now;
        host.lastSeenAt = Long.valueOf(now);
        devices.put(deviceId, host);
        Invite created = new Invite();
        created.codeHash = hashToken(code);
        created.expiresAt = now + INVITE_TTL_MS;
        invite = created;
        outcome.token = token;
        outcome.code = code;
        outcome.expiresAt = created.expiresAt;
        save();
        return outcome;
    }

    /**
     * 用一次性配对码加入。
     *
     * @param code     明文配对码（调用方已去空白并转大写）
     * @param deviceId 设备 id（非空）
     * @param name     显示名（可为空：新设备用 deviceId，老设备沿用原名）
     * @param canHost  请求方声明的 canHost（只会「加」不会「减」）
     * @param now      当前时间（毫秒）
     * @return 结果码 + 新设备令牌明文
     */
    public synchronized JoinOutcome join(String code, String deviceId, String name, boolean canHost, long now) {
        if (groupId == null) return new JoinOutcome(JoinStatus.NO_GROUP, null);
        if (code == null || code.isEmpty() || deviceId.isEmpty()) {
            return new JoinOutcome(JoinStatus.BAD_REQUEST, null);
        }
        if (invite == null || invite.expiresAt < now || !hashToken(code).equals(invite.codeHash)) {
            return new JoinOutcome(JoinStatus.BAD_CODE, null);
        }
        String token = newDeviceToken();
        Device existing = devices.get(deviceId);
        Device device = new Device();
        device.id = deviceId;
        device.name = name == null || name.isEmpty()
                ? (existing == null ? deviceId : existing.name)
                : name.substring(0, Math.min(40, name.length()));
        device.tokenHash = hashToken(token);
        device.canHost = canHost || (existing != null && existing.canHost);
        device.joinedAt = existing == null ? now : existing.joinedAt;
        device.lastSeenAt = Long.valueOf(now);
        devices.put(deviceId, device);
        // 一次性配对码：成功加入即作废
        invite = null;
        save();
        return new JoinOutcome(JoinStatus.OK, token);
    }

    /**
     * 生成一张新的配对码（主机才会走到这里，权限由 HostServer 判）。
     *
     * @param now 当前时间（毫秒）
     * @return {code, expiresAt}
     */
    public synchronized Map<String, Object> newInvite(long now) {
        String code = newInviteCode();
        Invite created = new Invite();
        created.codeHash = hashToken(code);
        created.expiresAt = now + INVITE_TTL_MS;
        invite = created;
        save();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("code", code);
        out.put("expiresAt", Long.valueOf(created.expiresAt));
        return out;
    }

    /**
     * 换主机。
     *
     * @param targetId 目标设备 id（非空且已在组里）
     * @param requestEpoch 请求方认为的 epoch（必须与当前一致，否则 409）
     * @return 结果码
     */
    public synchronized HostStatus changeHost(String targetId, long requestEpoch) {
        if (groupId == null) return HostStatus.NO_GROUP;
        Device target = targetId.isEmpty() ? null : devices.get(targetId);
        if (target == null) return HostStatus.NO_TARGET;
        if (requestEpoch != epoch) return HostStatus.EPOCH_STALE;
        if (!target.canHost) return HostStatus.CANNOT_HOST;
        if (!targetId.equals(hostDeviceId)) {
            hostDeviceId = targetId;
            epoch += 1;
            save();
        }
        return HostStatus.OK;
    }

    /**
     * 移除设备。
     *
     * @param targetId 目标设备 id
     * @return 结果码
     */
    public synchronized RevokeStatus revoke(String targetId) {
        if (groupId == null) return RevokeStatus.NO_GROUP;
        Device target = targetId.isEmpty() ? null : devices.get(targetId);
        if (target == null) return RevokeStatus.NO_TARGET;
        if (targetId.equals(hostDeviceId)) return RevokeStatus.IS_HOST;
        devices.remove(targetId);
        save();
        return RevokeStatus.OK;
    }

    /**
     * 按令牌找设备（只比 hash，明文不留存）。
     *
     * @param presented 请求里带的令牌明文
     * @return 设备；没有组或没匹配上为 null
     */
    public synchronized Device deviceByToken(String presented) {
        if (groupId == null || presented == null || presented.isEmpty()) return null;
        String hash = hashToken(presented);
        for (Device device : devices.values()) {
            if (constantTimeEquals(device.tokenHash, hash)) return device;
        }
        return null;
    }

    /**
     * 一次请求的鉴权：先比主口令（legacy），再比设备令牌。
     *
     * @param presented   请求里带的凭证明文（可能为空串）
     * @param masterToken 主口令（空串 = 没设）
     * @return 鉴权结果；不通过 null
     */
    public synchronized Auth authenticate(String presented, String masterToken) {
        if (presented == null || presented.isEmpty()) return null;
        if (masterToken != null && !masterToken.isEmpty() && constantTimeEquals(masterToken, presented)) {
            return new Auth(null, true);
        }
        Device device = deviceByToken(presented);
        return device == null ? null : new Auth(device, false);
    }

    /**
     * 记录设备最近一次出现；60 秒内不重复落盘（与电脑版 touchDevice 一致）。
     *
     * @param device 设备（可为 null）
     */
    public synchronized void touchDevice(Device device) {
        if (device == null) return;
        long now = System.currentTimeMillis();
        Long last = device.lastSeenAt;
        if (last != null && now - last.longValue() < TOUCH_THROTTLE_MS) return;
        device.lastSeenAt = Long.valueOf(now);
        save();
    }

    /** @return 主机当前是不是「有组」之外还需要额外的引导（没有组时为 true） */
    public synchronized boolean needsBootstrap() {
        return groupId == null;
    }

    // ── 落盘 ───────────────────────────────────────────────────────────────

    /**
     * 原子落盘 group.json（先写 .tmp 再改名）；失败只记日志，不抛给调用方。
     *
     * @return true = 成功
     */
    public synchronized boolean save() {
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("groupId", groupId);
        payload.put("groupName", groupName);
        payload.put("createdAt", Long.valueOf(createdAt));
        payload.put("hostDeviceId", hostDeviceId);
        payload.put("epoch", Integer.valueOf(epoch));
        Map<String, Object> deviceMap = new LinkedHashMap<String, Object>();
        for (Device device : devices.values()) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("id", device.id);
            item.put("name", device.name);
            item.put("tokenHash", device.tokenHash);
            item.put("canHost", Boolean.valueOf(device.canHost));
            item.put("joinedAt", Long.valueOf(device.joinedAt));
            item.put("lastSeenAt", device.lastSeenAt);
            deviceMap.put(device.id, item);
        }
        payload.put("devices", deviceMap);
        if (invite != null) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("codeHash", invite.codeHash);
            item.put("expiresAt", Long.valueOf(invite.expiresAt));
            payload.put("invite", item);
        }
        try {
            File parent = groupFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                return false;
            }
            File tmp = new File(groupFile.getPath() + ".tmp");
            writeAll(tmp, Json.write(payload));
            if (!tmp.renameTo(groupFile)) {
                if (groupFile.exists() && !groupFile.delete()) {
                    // 删不掉就覆盖写（下面这步会兜底）
                }
                if (!tmp.renameTo(groupFile)) {
                    writeAll(groupFile, Json.write(payload));
                    if (!tmp.delete()) {
                        // 临时文件删不掉不影响正确性
                    }
                }
            }
            return true;
        } catch (IOException failure) {
            return false;
        }
    }

    // ── 令牌与配对码 ───────────────────────────────────────────────────────

    /**
     * 生成一个新设备令牌（32 字符 base64url，24 随机字节 —— 与电脑版同构）。
     *
     * @return 令牌明文
     */
    public String newDeviceToken() {
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 生成一个一次性配对码（8 位，字符集见 {@link #CODE_ALPHABET}）。
     *
     * @return 码明文
     */
    public String newInviteCode() {
        StringBuilder sb = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            sb.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
        }
        return sb.toString();
    }

    /**
     * 令牌的 SHA-256 十六进制（与电脑版 hashToken 逐字节同口径）。
     *
     * @param value 明文
     * @return 64 位小写十六进制
     */
    public static String hashToken(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return toHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception missing) {
            // SHA-256 是 JDK 必备算法，走到这里说明平台坏了：宁可抛也不静默放行
            throw new IllegalStateException("平台缺少 SHA-256", missing);
        }
    }

    /**
     * 定长比较，避免按字节短路带来的时序差。
     *
     * @param a 一侧
     * @param b 另一侧
     * @return true = 完全一致
     */
    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 随机字节 → 十六进制（小写）。
     *
     * @param bytes 字节数
     * @return 十六进制文本
     */
    private String randomHex(int bytes) {
        byte[] raw = new byte[bytes];
        random.nextBytes(raw);
        return toHex(raw);
    }

    /**
     * 字节 → 小写十六进制。
     *
     * @param raw 字节
     * @return 文本
     */
    private static String toHex(byte[] raw) {
        StringBuilder sb = new StringBuilder(raw.length * 2);
        for (byte b : raw) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    // ── 文件小工具 ─────────────────────────────────────────────────────────

    /**
     * 读整个文本文件（UTF-8）。
     *
     * @param file 文件
     * @return 文本
     * @throws IOException 读失败
     */
    private static String readAll(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) out.write(buffer, 0, read);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // 关流失败不影响已读内容
            }
        }
    }

    /**
     * 整份写入（UTF-8，覆盖）。
     *
     * @param file 目标文件
     * @param text 内容
     * @throws IOException 写失败
     */
    private static void writeAll(File file, String text) throws IOException {
        OutputStream out = new FileOutputStream(file, false);
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
                // 同上
            }
        }
    }
}
