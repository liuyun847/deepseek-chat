package ds.app.host;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;

/**
 * 主机侧的记录库：内存里一张 key → 记录的映射表，落盘是整份 JSON 快照。
 *
 * 与电脑版的对应关系
 * ================
 *   - 文件结构与 sync-server/data/sync-data.json 完全一致：
 *     {@code {format, version, updatedAt, records:{"kind:id": record}}}
 *     —— 这份文件可以直接拷到电脑上被电脑版读，反之亦然。
 *   - 合并规则全在 {@link SyncRecords}（normalize / compare / collapseDeletedSessions），
 *     本类只负责「按规则合并」「统计」「排序」「落盘」。
 *   - 落盘去抖 200ms（与电脑版 FLUSH_DELAY 一致），stop() 时强制落一次。
 *
 * 刻意**没有**做的事（与电脑版的差别，见 PHONE-HOST-P2.md 的已知差异清单）
 * ==============================================================
 *   - 不做 reconcileWithDisk：电脑版会先 stat 一次数据文件，被外部改过就重读并合并。
 *     手机上的数据文件只有本进程会写（没有「另一个 8788 实例」这种东西），
 *     每请求 stat 一次纯属浪费电，因此跳过。
 *
 * 线程安全：内部所有可变状态都由 {@link #lock} 保护；调用方（HostServer）把请求处理串行化，
 * 落盘由 Timer 线程在锁外完成 I/O。
 */
public final class SyncStore {

    /** 落盘文件名（与电脑版一致）。 */
    public static final String DATA_FILE = "sync-data.json";

    /** 落盘去抖窗口（毫秒）。 */
    private static final long FLUSH_DELAY_MS = 200L;

    private final File dataFile;

    private final Object lock = new Object();

    /** key（kind:id）→ 规范化后的记录。 */
    private final LinkedHashMap<String, Map<String, Object>> records =
            new LinkedHashMap<String, Map<String, Object>>();

    private boolean dirty;

    private Timer timer;

    /** 最近一次落盘失败的原因（空串 = 没失败过），供状态展示与日志。 */
    private volatile String lastError = "";

    /**
     * @param dataFile 数据文件（不存在时按空库启动，第一次有变更才创建）
     */
    public SyncStore(File dataFile) {
        this.dataFile = dataFile;
    }

    /** @return 数据文件路径（日志用） */
    public File file() {
        return dataFile;
    }

    /** @return 最近一次落盘失败的原因；没有失败为空串 */
    public String lastError() {
        return lastError;
    }

    /**
     * 从磁盘读一份完整视图；文件不存在、不是本服务的格式、或坏 JSON 时按空库启动。
     *
     * 与电脑版一致：坏文件不让服务起不来（宁可先空库跑，也别让开关点了没反应）。
     */
    public void load() {
        synchronized (lock) {
            records.clear();
            if (!dataFile.isFile()) return;
            String text;
            try {
                text = readAll(dataFile);
            } catch (IOException unreadable) {
                lastError = "读数据文件失败：" + unreadable;
                return;
            }
            Map<String, Object> parsed = Json.parseObject(text);
            if (parsed == null || !SyncRecords.FORMAT.equals(Json.string(parsed, "format"))) {
                lastError = "数据文件不是本服务的格式，按空库启动";
                return;
            }
            Map<String, Object> stored = Json.asObject(parsed.get("records"));
            if (stored == null) return;
            for (Map.Entry<String, Object> entry : stored.entrySet()) {
                Map<String, Object> record = SyncRecords.normalize(entry.getValue());
                if (record != null) records.put(entry.getKey(), record);
            }
            // 外部写进来的会话墓碑要立刻把它的消息也墓碑化（与电脑版 adoptRecords 的收尾一致）
            SyncRecords.collapseDeletedSessions(records);
        }
    }

    /** @return 记录条数 */
    public int size() {
        synchronized (lock) {
            return records.size();
        }
    }

    /**
     * 当前记录表的只读视图（调用方不得修改）。
     *
     * @return key → 记录
     */
    public Map<String, Map<String, Object>> records() {
        return records;
    }

    /**
     * /api/health 的计数。
     *
     * @return {records, sessions, messages, prompts, settings, tombstones}
     */
    public Map<String, Object> stats() {
        synchronized (lock) {
            return SyncRecords.stats(records);
        }
    }

    /**
     * 全量记录（按主键升序），/api/state 与 /api/sync 的响应体用它。
     *
     * @return 记录列表
     */
    public List<Object> allRecords() {
        synchronized (lock) {
            return SyncRecords.allRecords(records);
        }
    }

    /**
     * 逐条按 LWW 合并推送上来的记录。
     *
     * @param incoming 已通过 {@link SyncRecords#normalize} 的记录
     * @return 长度为 2 的数组：{accepted, rejected}（与电脑版 applied 字段同名同义）
     */
    public int[] push(List<Map<String, Object>> incoming) {
        int accepted = 0;
        int rejected = 0;
        synchronized (lock) {
            for (Map<String, Object> record : incoming) {
                String key = SyncRecords.keyOf(record);
                Map<String, Object> existing = records.get(key);
                if (existing == null) {
                    records.put(key, record);
                    accepted++;
                    continue;
                }
                if (SyncRecords.compare(record, existing) > 0) {
                    records.put(key, record);
                    accepted++;
                } else {
                    rejected++;
                }
            }
            if (accepted > 0) markDirtyLocked();
        }
        return new int[]{accepted, rejected};
    }

    /**
     * 会话墓碑连带墓碑化消息（推送合并之后调用一次，与电脑版同序）。
     *
     * @return 被墓碑化的消息条数
     */
    public int collapseDeletedSessions() {
        synchronized (lock) {
            int collapsed = SyncRecords.collapseDeletedSessions(records);
            if (collapsed > 0) markDirtyLocked();
            return collapsed;
        }
    }

    /**
     * 标记「内存比磁盘新」，{@link #FLUSH_DELAY_MS} 毫秒后落盘。
     *
     * 调用方必须持有 {@link #lock}。
     */
    private void markDirtyLocked() {
        dirty = true;
        if (timer != null) return;
        timer = new Timer("ds-host-flush", true);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                synchronized (lock) {
                    timer = null;
                    if (!dirty) return;
                }
                flush();
            }
        }, FLUSH_DELAY_MS);
    }

    /**
     * 立刻落盘（原子写：先写 .tmp 再改名，进程被杀不会留半个 JSON）。
     *
     * @return true = 成功；失败原因记进 {@link #lastError()}
     */
    public boolean flush() {
        String payload;
        synchronized (lock) {
            dirty = false;
            if (timer != null) {
                timer.cancel();
                timer = null;
            }
            Map<String, Object> snapshot = new LinkedHashMap<String, Object>();
            snapshot.put("format", SyncRecords.FORMAT);
            snapshot.put("version", Long.valueOf(SyncRecords.VERSION));
            snapshot.put("updatedAt", Long.valueOf(System.currentTimeMillis()));
            // 按 key 排序，与电脑版 flush() 的 sort 一致（文件 diff 起来好读）
            Map<String, Object> sorted = new LinkedHashMap<String, Object>();
            List<String> keys = new ArrayList<String>(records.keySet());
            java.util.Collections.sort(keys);
            for (String key : keys) sorted.put(key, records.get(key));
            snapshot.put("records", sorted);
            payload = Json.write(snapshot);
        }
        try {
            File parent = dataFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                throw new IOException("建不了目录：" + parent);
            }
            File tmp = new File(dataFile.getPath() + ".tmp");
            writeAll(tmp, payload);
            if (!tmp.renameTo(dataFile)) {
                // Windows 上目标存在时 rename 可能失败：先删再改名，最后兜底整份覆盖
                if (dataFile.exists() && !dataFile.delete()) {
                    // 删不掉就覆盖写，宁可失去「原子」也不让数据只留在内存里
                }
                if (!tmp.renameTo(dataFile)) {
                    writeAll(dataFile, payload);
                    if (!tmp.delete()) {
                        // 临时文件删不掉不影响正确性，下次写入会覆盖它
                    }
                }
            }
            lastError = "";
            return true;
        } catch (IOException failure) {
            lastError = "落盘失败：" + failure;
            synchronized (lock) {
                dirty = true;
            }
            return false;
        }
    }

    /** 停服务时调用：取消去抖计时器并把未落盘的改动写下去。 */
    public void close() {
        synchronized (lock) {
            if (timer != null) {
                timer.cancel();
                timer = null;
            }
        }
        flush();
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
            closeQuietly(in);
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
            closeQuietly(out);
        }
    }

    /**
     * 关流并吞掉异常（关不掉无碍：数据已经 flush 过了）。
     *
     * @param stream 流
     */
    private static void closeQuietly(java.io.Closeable stream) {
        if (stream == null) return;
        try {
            stream.close();
        } catch (IOException ignored) {
            // 关流失败不影响已经写入的数据
        }
    }
}
