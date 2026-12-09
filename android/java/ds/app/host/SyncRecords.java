package ds.app.host;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 同步记录的结构定义与合并规则（**逐条对应** sync-server/server.mjs 与
 * src/services/sync/protocol.ts 的那一份，改一侧必须同步改这里）。
 *
 * 为什么三份实现必须一致
 * ====================
 * 「这条记录合不合法」「两条记录谁更新」「会话删了它的消息怎么办」这三件事只要有一端判断
 * 不同，就会出现「A 端认为要推、B 端整批 400」或者「来回同步永不收敛」。所以本类的每个方法
 * 在上面两处的同名函数上都能找到一一对应：
 *   normalize            ↔ server.mjs normalizeRecord / protocol.ts normalizeRecord
 *   compare              ↔ compareRecords（updatedAt 大者胜，相等时 device 字典序大者胜）
 *   collapseDeletedSessions ↔ collapseDeletedSessions（会话墓碑连带墓碑化它的消息）
 *   stats                ↔ server.mjs stats()
 *
 * 记录形状（线上格式，字段顺序与电脑版一致）
 * ========================================
 *   { kind, id, updatedAt, device, data, [sessionId], [deletedAt] }
 *   kind ∈ session / message / settings / prompt / prompt-selection
 *
 * 线程安全：全部是无状态静态方法。
 */
public final class SyncRecords {

    /** 协议标识：客户端与服务端必须一致，否则拒绝（两端都叫这个名字）。 */
    public static final String FORMAT = "chat-demo-sync";

    /**
     * 协议版本。
     * v1 → v2：新增 settings / prompt / prompt-selection 三种记录（与电脑版同一个数字）。
     */
    public static final long VERSION = 2L;

    /** 单次请求体上限（32 MB），与电脑版 MAX_BODY / 客户端 MAX_SYNC_BYTES 一致。 */
    public static final int MAX_BODY = 32 * 1024 * 1024;

    /** 设置记录的固定 id。 */
    public static final String SETTINGS_RECORD_ID = "device-agnostic";

    /** 选中项记录的固定 id。 */
    public static final String PROMPT_SELECTION_RECORD_ID = "selected";

    /** 提示词名长度上限。 */
    public static final int PROMPT_NAME_MAX = 60;

    /** 提示词内容长度上限。 */
    public static final int PROMPT_CONTENT_MAX = 4000;

    private static final String[] LOCALES = {"zh-CN", "en-US"};
    private static final String[] THEME_PREFERENCES = {"light", "dark", "system"};
    private static final String[] REASONING_EFFORTS = {"low", "high", "max"};
    private static final String[] FONT_SCALES = {"small", "normal", "large"};

    private SyncRecords() {
    }

    /**
     * 记录主键。
     *
     * @param kind 种类
     * @param id   记录 id
     * @return "kind:id"
     */
    public static String key(String kind, String id) {
        return kind + ":" + id;
    }

    /**
     * 记录主键（从一条记录里取）。
     *
     * @param record 记录
     * @return "kind:id"
     */
    public static String keyOf(Map<String, Object> record) {
        return key(Json.string(record, "kind"), Json.string(record, "id"));
    }

    /**
     * 是不是墓碑（deletedAt 非空）。
     *
     * @param record 记录
     * @return true = 内容已删除，data 必为 null
     */
    public static boolean isTombstone(Map<String, Object> record) {
        return record != null && record.get("deletedAt") != null;
    }

    /**
     * 校验并规范化一条外部传入的记录。
     *
     * 对应 server.mjs 的 normalizeRecord：不合法返回 null，由调用方**整体**拒绝（不留半个事务）。
     *
     * @param value 请求体里的一条记录（未知结构）
     * @return 规范化后的记录；不合法 null
     */
    public static Map<String, Object> normalize(Object value) {
        Map<String, Object> source = Json.asObject(value);
        if (source == null) return null;
        String kind = Json.string(source, "kind");
        String id = Json.string(source, "id");
        String sessionId = Json.string(source, "sessionId");
        Long updatedAt = Json.integer(source, "updatedAt");
        String device = Json.string(source, "device");
        Object deletedAtRaw = source.get("deletedAt");
        Object data = source.get("data");

        boolean known = "session".equals(kind) || "message".equals(kind) || "settings".equals(kind)
                || "prompt".equals(kind) || "prompt-selection".equals(kind);
        if (!known) return null;
        if (id == null || id.isEmpty()) return null;
        // 电脑版用 typeof === 'number' && isFinite && >= 0；整数化只是为了让 Java 侧好比较
        Double updatedNumber = Json.number(source, "updatedAt");
        if (updatedNumber == null || updatedNumber.isNaN() || updatedNumber.isInfinite()
                || updatedNumber.doubleValue() < 0) {
            return null;
        }
        if (updatedAt == null) updatedAt = Long.valueOf((long) Math.floor(updatedNumber.doubleValue()));
        if (device == null || device.isEmpty()) return null;
        boolean tombstone = deletedAtRaw != null;
        Long deletedAt = null;
        if (tombstone) {
            deletedAt = Json.integer(source, "deletedAt");
            if (deletedAt == null) return null;
        }
        // 设置与选中项是「永远存在」的整份记录，没有删除语义：墓碑一律非法，
        // 否则一次读取失败就能把对端那份设置墓碑掉，之后再也拉不回来。
        if (tombstone && ("settings".equals(kind) || "prompt-selection".equals(kind))) return null;
        if ("settings".equals(kind) && !SETTINGS_RECORD_ID.equals(id)) return null;
        if ("prompt-selection".equals(kind) && !PROMPT_SELECTION_RECORD_ID.equals(id)) return null;
        Map<String, Object> dataObject = Json.asObject(data);
        if (!tombstone && dataObject == null) return null;
        if ("message".equals(kind) && sessionId == null) return null;

        Map<String, Object> record = new LinkedHashMap<String, Object>();
        record.put("kind", kind);
        record.put("id", id);
        record.put("updatedAt", updatedAt);
        record.put("device", device);
        record.put("data", null);
        if ("message".equals(kind)) record.put("sessionId", sessionId);
        if (tombstone) {
            record.put("deletedAt", deletedAt);
            return record;
        }
        if ("message".equals(kind)) {
            String role = Json.string(dataObject, "role");
            if (!"user".equals(role) && !"assistant".equals(role)) return null;
            record.put("data", dataObject);
            return record;
        }
        if ("session".equals(kind)) {
            if (Json.string(dataObject, "id") == null || Json.string(dataObject, "title") == null) return null;
            record.put("data", dataObject);
            return record;
        }
        if ("settings".equals(kind)) {
            Map<String, Object> settings = sanitizeSettings(dataObject);
            if (settings == null) return null;
            record.put("data", settings);
            return record;
        }
        if ("prompt".equals(kind)) {
            Map<String, Object> prompt = sanitizePrompt(dataObject, id);
            if (prompt == null) return null;
            record.put("data", prompt);
            return record;
        }
        Map<String, Object> selection = sanitizeSelection(dataObject);
        if (selection == null) return null;
        record.put("data", selection);
        return record;
    }

    /**
     * 比较两条记录的版本：updatedAt 大者胜；相等时 device 字典序大者胜。
     *
     * 后一条是刻意加的：纯毫秒 LWW 在撞车时两端会各留各的、永久分叉；加上这条确定性规则后，
     * 无论谁先同步都收敛到同一份。
     *
     * @param a 记录 A
     * @param b 记录 B
     * @return 正数表示 A 更新，负数表示 B 更新，0 表示同版本
     */
    public static int compare(Map<String, Object> a, Map<String, Object> b) {
        long left = updatedAtOf(a);
        long right = updatedAtOf(b);
        if (left != right) return left > right ? 1 : -1;
        String deviceA = Json.string(a, "device");
        String deviceB = Json.string(b, "device");
        if (deviceA == null) deviceA = "";
        if (deviceB == null) deviceB = "";
        if (deviceA.equals(deviceB)) return 0;
        return deviceA.compareTo(deviceB) > 0 ? 1 : -1;
    }

    /**
     * 取 updatedAt（缺失按 0）。
     *
     * @param record 记录
     * @return 毫秒时间戳
     */
    private static long updatedAtOf(Map<String, Object> record) {
        Long value = Json.integer(record, "updatedAt");
        return value == null ? 0L : value.longValue();
    }

    /**
     * 会话已删除时，其消息记录一律墓碑化。
     *
     * 墓碑字段只由会话墓碑推导（不看消息自己的时间戳），因此各端算出完全相同的记录，
     * 不会出现「A 端墓碑、B 端活记录」互相推翻的来回同步。
     *
     * @param records 记录表（原地修改；key → record）
     * @return 被连带墓碑化的消息条数
     */
    public static int collapseDeletedSessions(Map<String, Map<String, Object>> records) {
        int collapsed = 0;
        // 先把会话墓碑收集起来，避免边遍历边改（改的是别的记录，但省一层「到底改了几次」的心智负担）
        List<Map<String, Object>> deadSessions = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> record : records.values()) {
            if (!"session".equals(Json.string(record, "kind"))) continue;
            if (record.get("deletedAt") == null) continue;
            deadSessions.add(record);
        }
        if (deadSessions.isEmpty()) return 0;
        for (Map<String, Object> session : deadSessions) {
            String sessionId = Json.string(session, "id");
            for (Map<String, Object> record : records.values()) {
                if (!"message".equals(Json.string(record, "kind"))) continue;
                if (!sessionId.equals(Json.string(record, "sessionId"))) continue;
                if (record.get("deletedAt") != null) continue;
                record.put("updatedAt", session.get("updatedAt"));
                record.put("device", session.get("device"));
                record.put("deletedAt", session.get("deletedAt"));
                record.put("data", null);
                collapsed++;
            }
        }
        return collapsed;
    }

    /**
     * 统计（/api/health 用）：活记录与墓碑分开数，设置/提示词单独计数。
     *
     * @param records 记录表
     * @return {records, sessions, messages, prompts, settings, tombstones}（保序）
     */
    public static Map<String, Object> stats(Map<String, Map<String, Object>> records) {
        long sessions = 0;
        long messages = 0;
        long prompts = 0;
        long settings = 0;
        long tombstones = 0;
        for (Map<String, Object> record : records.values()) {
            boolean dead = record.get("deletedAt") != null;
            if (dead) tombstones++;
            String kind = Json.string(record, "kind");
            if (dead) continue;
            if ("session".equals(kind)) sessions++;
            else if ("message".equals(kind)) messages++;
            else if ("prompt".equals(kind)) prompts++;
            else if ("settings".equals(kind)) settings++;
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("records", Long.valueOf(records.size()));
        out.put("sessions", Long.valueOf(sessions));
        out.put("messages", Long.valueOf(messages));
        out.put("prompts", Long.valueOf(prompts));
        out.put("settings", Long.valueOf(settings));
        out.put("tombstones", Long.valueOf(tombstones));
        return out;
    }

    /**
     * 全量记录，按主键字符串升序（与电脑版 allRecords() 同序：UTF-16 码元比较）。
     *
     * @param records 记录表
     * @return 排好序的记录列表（新列表，元素仍是同一批对象）
     */
    public static List<Object> allRecords(Map<String, Map<String, Object>> records) {
        List<String> keys = new ArrayList<String>(records.keySet());
        java.util.Collections.sort(keys);
        List<Object> out = new ArrayList<Object>(keys.size());
        for (String key : keys) out.add(records.get(key));
        return out;
    }

    // ── 内容白名单 ─────────────────────────────────────────────────────────

    /**
     * 校验并「白名单化」一份可同步设置（对应 server.mjs sanitizeSettings）。
     *
     * 只保留十个字段：apiKey / syncDeviceId / syncDeviceName 等即使被客户端塞进来也会在这里
     * 消失，数据文件里因此不可能出现 API Key，也不会有设备名。
     *
     * @param value 未知结构
     * @return 规范化后的设置；字段缺失或类型不对 null
     */
    static Map<String, Object> sanitizeSettings(Map<String, Object> value) {
        if (value == null) return null;
        String locale = Json.string(value, "locale");
        String themePreference = Json.string(value, "themePreference");
        String model = Json.string(value, "model");
        String reasoningEffort = Json.string(value, "reasoningEffort");
        String syncServerUrl = Json.string(value, "syncServerUrl");
        Boolean thinking = Json.bool(value, "thinking");
        Boolean search = Json.bool(value, "search");
        Boolean siderCollapsed = Json.bool(value, "siderCollapsed");
        if (!oneOf(locale, LOCALES) || !oneOf(themePreference, THEME_PREFERENCES)) return null;
        if (!oneOf(reasoningEffort, REASONING_EFFORTS)) return null;
        if (model == null || model.isEmpty()) return null;
        if (thinking == null || search == null) return null;
        if (siderCollapsed == null) return null;
        if (syncServerUrl == null) return null;
        // fontScale 是后加的键：老客户端写的记录里没有它，缺省按 normal 补齐，
        // 否则一份老记录会整条判非法，那台设备设置就再也同步不上
        Object fontScaleRaw = value.get("fontScale");
        String fontScale = fontScaleRaw == null ? "normal" : Json.string(value, "fontScale");
        if (!oneOf(fontScale, FONT_SCALES)) return null;
        Object locationRaw = value.get("location");
        Map<String, Object> location = null;
        if (locationRaw != null) {
            Map<String, Object> raw = Json.asObject(locationRaw);
            if (raw == null) return null;
            String region = Json.string(raw, "region");
            if (region == null || region.isEmpty()) return null;
            if (Json.has(raw, "province") && Json.string(raw, "province") == null) return null;
            if (Json.has(raw, "city") && Json.string(raw, "city") == null) return null;
            location = new LinkedHashMap<String, Object>();
            location.put("region", region);
            if (Json.string(raw, "province") != null) location.put("province", Json.string(raw, "province"));
            if (Json.string(raw, "city") != null) location.put("city", Json.string(raw, "city"));
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("locale", locale);
        out.put("themePreference", themePreference);
        out.put("fontScale", fontScale);
        out.put("location", location);
        out.put("model", model);
        out.put("reasoningEffort", reasoningEffort);
        out.put("thinking", thinking);
        out.put("search", search);
        out.put("siderCollapsed", siderCollapsed);
        out.put("syncServerUrl", syncServerUrl);
        return out;
    }

    /**
     * 校验并重建一份提示词记录内容（id 必须与记录的 id 一致）。
     *
     * @param value 未知结构
     * @param id    记录的 id
     * @return {id, name, content, createdAt}；不合法 null
     */
    static Map<String, Object> sanitizePrompt(Map<String, Object> value, String id) {
        if (value == null) return null;
        String valueId = Json.string(value, "id");
        if (valueId == null || !valueId.equals(id)) return null;
        String name = Json.string(value, "name");
        if (name == null || name.isEmpty() || name.length() > PROMPT_NAME_MAX) return null;
        String content = Json.string(value, "content");
        if (content == null || content.isEmpty() || content.length() > PROMPT_CONTENT_MAX) return null;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("id", id);
        out.put("name", name);
        out.put("content", content);
        out.put("createdAt", stampOf(value.get("createdAt")));
        return out;
    }

    /**
     * 校验并重建一份「当前选中项」记录内容。
     *
     * @param value 未知结构
     * @return {selectedId}；不合法 null
     */
    static Map<String, Object> sanitizeSelection(Map<String, Object> value) {
        if (value == null) return null;
        if (!value.containsKey("selectedId")) return null;
        Object selectedId = value.get("selectedId");
        if (selectedId != null && !(selectedId instanceof String)) return null;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("selectedId", selectedId);
        return out;
    }

    /**
     * 非负整数时间戳；非法一律 0（与 protocol.ts / server.mjs 的 stampOf 同义）。
     *
     * @param value 任意值
     * @return 毫秒时间戳
     */
    static Long stampOf(Object value) {
        Double number = value instanceof Long ? ((Long) value).doubleValue()
                : (value instanceof Double ? (Double) value : null);
        if (number == null || number.isNaN() || number.isInfinite() || number.doubleValue() <= 0) {
            return Long.valueOf(0L);
        }
        return Long.valueOf((long) Math.floor(number.doubleValue()));
    }

    /**
     * 值是否属于白名单。
     *
     * @param value   值
     * @param allowed 允许的取值
     * @return true = 命中
     */
    private static boolean oneOf(String value, String[] allowed) {
        if (value == null) return false;
        for (String item : allowed) {
            if (item.equals(value)) return true;
        }
        return false;
    }
}
