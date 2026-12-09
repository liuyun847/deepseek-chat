package ds.app.host;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 JSON 编解码器（纯 JDK，不依赖 org.json / Gson / Jackson）。
 *
 * 为什么自己写
 * ============
 * 手机端要按电脑版 sync-server 的线上格式收发记录；桌面 JDK 里没有 org.json
 * （那是 android.jar 才有的），而本仓库的取向是「零第三方依赖」。协议用到的 JS 值只有
 * object / array / string / number / boolean / null 六种，解析 + 序列化约 300 行就能覆盖，
 * 比引一个 jar 便宜得多。
 *
 * 值映射（与 JS 一一对应）
 * ======================
 *   object  → {@code LinkedHashMap<String,Object>}（**保序**：输出字段顺序与输入一致，
 *             便于和电脑版的 JSON 逐字节对照）
 *   array   → {@code ArrayList<Object>}
 *   string  → {@link String}
 *   number  → 整数用 {@link Long}，带小数点/指数用 {@link Double}
 *   boolean → {@link Boolean}
 *   null    → {@code null}
 *
 * 与 JSON.stringify 的差异（已知，且都不影响同步数据）
 * ==================================================
 *   - 极大/极小的浮点数：JS 写 1e+21，这里写 Double.toString 的结果（1.0E21）。同步记录里的
 *     数字都是毫秒时间戳与序号，属整数，两边输出完全一致。
 *   - 孤立代理对（lone surrogate）不转义：正常文本里不会出现。
 *
 * 线程安全：无状态，静态方法可并发调用。
 */
public final class Json {

    /** 解析失败（把位置写进消息，方便定位坏请求体）。 */
    public static final class ParseException extends Exception {

        private static final long serialVersionUID = 1L;

        /**
         * @param message 说明（含出错下标）
         */
        ParseException(String message) {
            super(message);
        }
    }

    /** 嵌套深度上限：防「[[[[[…」把栈打穿（正常记录不超过 10 层）。 */
    private static final int MAX_DEPTH = 64;

    private Json() {
    }

    // ── 解析 ───────────────────────────────────────────────────────────────

    /**
     * 解析一段 JSON 文本。
     *
     * @param text JSON 文本（末尾允许空白；不允许注释）
     * @return 解析结果（类型见类注释）
     * @throws ParseException 语法错误、文本为 null、或嵌套过深
     */
    public static Object parse(String text) throws ParseException {
        if (text == null) throw new ParseException("JSON 文本为 null");
        Cursor cursor = new Cursor(text);
        cursor.skipSpaces();
        Object value = cursor.readValue(0);
        cursor.skipSpaces();
        if (!cursor.atEnd()) {
            throw new ParseException("JSON 末尾有多余内容（下标 " + cursor.index + "）");
        }
        return value;
    }

    /**
     * 解析成对象；不是对象时返回 null。
     *
     * @param text JSON 文本
     * @return 对象；解析失败或不是对象时 null（调用方按「空体 / 坏体」处理）
     */
    public static Map<String, Object> parseObject(String text) {
        try {
            Object value = parse(text);
            return asObject(value);
        } catch (ParseException malformed) {
            return null;
        }
    }

    /**
     * 序列化成一行（无缩进、无换行）。
     *
     * @param value 任意受支持的值
     * @return JSON 文本
     * @throws IllegalArgumentException 遇到不支持的类型（编程错误，不该发生）
     */
    public static String write(Object value) {
        StringBuilder sb = new StringBuilder(256);
        writeValue(sb, value);
        return sb.toString();
    }

    // ── 取值助手 ───────────────────────────────────────────────────────────

    /**
     * 把值当对象取。
     *
     * @param value 任意值
     * @return Map；不是对象时为 null
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    /**
     * 把值当数组取。
     *
     * @param value 任意值
     * @return List；不是数组时为 null
     */
    @SuppressWarnings("unchecked")
    public static List<Object> asArray(Object value) {
        return value instanceof List ? (List<Object>) value : null;
    }

    /**
     * 读字符串字段。
     *
     * @param object 对象（可为 null）
     * @param key    键
     * @return 字符串值；不存在或不是字符串时 null
     */
    public static String string(Map<String, Object> object, String key) {
        if (object == null) return null;
        Object value = object.get(key);
        return value instanceof String ? (String) value : null;
    }

    /**
     * 读整数。JS 的 Number 没有整数/浮点之分，这里只认「没有小数部分」的数字。
     *
     * @param object 对象（可为 null）
     * @param key    键
     * @return 整数；不存在、不是数字或带小数时 null
     */
    public static Long integer(Map<String, Object> object, String key) {
        if (object == null) return null;
        Object value = object.get(key);
        // 解析出来的整数是 Long，但服务端自己构造的对象里可能放的是 Integer（如组 epoch）：
        // 两种都得认，否则「自己写的字段自己读不出来」（阶段 2 对拍时真踩过）
        if (value instanceof Long) return (Long) value;
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return Long.valueOf(((Number) value).longValue());
        }
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (!Double.isInfinite(d) && !Double.isNaN(d) && d == Math.rint(d)
                    && Math.abs(d) < 9.007199254740992E15) {
                return (long) d;
            }
        }
        return null;
    }

    /**
     * 读数字（整数或浮点）成 double。
     *
     * @param object 对象（可为 null）
     * @param key    键
     * @return 数值；不存在或不是数字时 null
     */
    public static Double number(Map<String, Object> object, String key) {
        if (object == null) return null;
        Object value = object.get(key);
        if (value instanceof Long) return ((Long) value).doubleValue();
        if (value instanceof Double) return (Double) value;
        return null;
    }

    /**
     * 读布尔。
     *
     * @param object 对象（可为 null）
     * @param key    键
     * @return true / false；不存在或不是布尔时 null
     */
    public static Boolean bool(Map<String, Object> object, String key) {
        if (object == null) return null;
        Object value = object.get(key);
        return value instanceof Boolean ? (Boolean) value : null;
    }

    /**
     * 有没有这个键（区分「键不存在」与「键为 null」，协议里这两者语义不同）。
     *
     * @param object 对象（可为 null）
     * @param key    键
     * @return true = 键存在
     */
    public static boolean has(Map<String, Object> object, String key) {
        return object != null && object.containsKey(key);
    }

    // ── 写 ─────────────────────────────────────────────────────────────────

    /**
     * 递归写值。
     *
     * @param sb    输出缓冲
     * @param value 值
     * @throws IllegalArgumentException 不支持的类型
     */
    private static void writeValue(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
            return;
        }
        if (value instanceof String) {
            writeString(sb, (String) value);
            return;
        }
        if (value instanceof Boolean) {
            sb.append(((Boolean) value).booleanValue() ? "true" : "false");
            return;
        }
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                // JS 的 JSON.stringify 把 NaN/Infinity 写成 null
                sb.append("null");
            } else if (d == Math.rint(d) && Math.abs(d) < 1e15) {
                sb.append((long) d);
            } else {
                sb.append(Double.toString(d));
            }
            return;
        }
        if (value instanceof Number) {
            sb.append(((Number) value).longValue());
            return;
        }
        List<Object> array = asArray(value);
        if (array != null) {
            sb.append('[');
            for (int i = 0; i < array.size(); i++) {
                if (i > 0) sb.append(',');
                writeValue(sb, array.get(i));
            }
            sb.append(']');
            return;
        }
        Map<String, Object> object = asObject(value);
        if (object != null) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> entry : object.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                writeString(sb, entry.getKey());
                sb.append(':');
                writeValue(sb, entry.getValue());
            }
            sb.append('}');
            return;
        }
        throw new IllegalArgumentException("不支持的 JSON 值类型：" + value.getClass().getName());
    }

    /**
     * 写字符串，转义规则对齐 JSON.stringify：只转义引号、反斜杠与控制字符，其余原样输出。
     *
     * @param sb   输出缓冲
     * @param text 原文
     */
    private static void writeString(StringBuilder sb, String text) {
        sb.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        String hex = Integer.toHexString(c);
                        sb.append("\\u");
                        for (int pad = hex.length(); pad < 4; pad++) sb.append('0');
                        sb.append(hex);
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
    }

    // ── 解析游标 ───────────────────────────────────────────────────────────

    /** 递归下降的内部状态：一段文本 + 当前下标。 */
    private static final class Cursor {

        private final String text;

        private int index;

        Cursor(String text) {
            this.text = text;
        }

        boolean atEnd() {
            return index >= text.length();
        }

        void skipSpaces() {
            while (index < text.length()) {
                char c = text.charAt(index);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    index++;
                } else {
                    break;
                }
            }
        }

        /**
         * 读一个值。
         *
         * @param depth 当前嵌套深度
         * @return 值
         * @throws ParseException 语法错误
         */
        Object readValue(int depth) throws ParseException {
            if (depth > MAX_DEPTH) throw new ParseException("JSON 嵌套过深（>" + MAX_DEPTH + " 层）");
            if (atEnd()) throw new ParseException("JSON 意外结束");
            char c = text.charAt(index);
            switch (c) {
                case '{':
                    return readObject(depth);
                case '[':
                    return readArray(depth);
                case '"':
                    return readString();
                case 't':
                    expect("true");
                    return Boolean.TRUE;
                case 'f':
                    expect("false");
                    return Boolean.FALSE;
                case 'n':
                    expect("null");
                    return null;
                default:
                    return readNumber();
            }
        }

        private Map<String, Object> readObject(int depth) throws ParseException {
            Map<String, Object> object = new LinkedHashMap<String, Object>();
            index++; // '{'
            skipSpaces();
            if (!atEnd() && text.charAt(index) == '}') {
                index++;
                return object;
            }
            while (true) {
                skipSpaces();
                if (atEnd() || text.charAt(index) != '"') {
                    throw new ParseException("对象的键必须是字符串（下标 " + index + "）");
                }
                String key = readString();
                skipSpaces();
                if (atEnd() || text.charAt(index) != ':') {
                    throw new ParseException("键后面缺冒号（下标 " + index + "）");
                }
                index++;
                skipSpaces();
                object.put(key, readValue(depth + 1));
                skipSpaces();
                if (atEnd()) throw new ParseException("对象没有闭合（下标 " + index + "）");
                char c = text.charAt(index);
                if (c == ',') {
                    index++;
                    continue;
                }
                if (c == '}') {
                    index++;
                    return object;
                }
                throw new ParseException("对象里出现意外字符 '" + c + "'（下标 " + index + "）");
            }
        }

        private List<Object> readArray(int depth) throws ParseException {
            List<Object> array = new ArrayList<Object>();
            index++; // '['
            skipSpaces();
            if (!atEnd() && text.charAt(index) == ']') {
                index++;
                return array;
            }
            while (true) {
                skipSpaces();
                array.add(readValue(depth + 1));
                skipSpaces();
                if (atEnd()) throw new ParseException("数组没有闭合（下标 " + index + "）");
                char c = text.charAt(index);
                if (c == ',') {
                    index++;
                    continue;
                }
                if (c == ']') {
                    index++;
                    return array;
                }
                throw new ParseException("数组里出现意外字符 '" + c + "'（下标 " + index + "）");
            }
        }

        private String readString() throws ParseException {
            index++; // 开引号
            StringBuilder sb = new StringBuilder(32);
            while (true) {
                if (atEnd()) throw new ParseException("字符串没有闭合（下标 " + index + "）");
                char c = text.charAt(index++);
                if (c == '"') return sb.toString();
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                if (atEnd()) throw new ParseException("转义符后续缺失（下标 " + index + "）");
                char escape = text.charAt(index++);
                switch (escape) {
                    case '"':
                        sb.append('"');
                        break;
                    case '\\':
                        sb.append('\\');
                        break;
                    case '/':
                        sb.append('/');
                        break;
                    case 'b':
                        sb.append('\b');
                        break;
                    case 'f':
                        sb.append('\f');
                        break;
                    case 'n':
                        sb.append('\n');
                        break;
                    case 'r':
                        sb.append('\r');
                        break;
                    case 't':
                        sb.append('\t');
                        break;
                    case 'u':
                        if (index + 4 > text.length()) {
                            throw new ParseException("\\u 转义不完整（下标 " + index + "）");
                        }
                        int code = 0;
                        for (int k = 0; k < 4; k++) {
                            int digit = Character.digit(text.charAt(index + k), 16);
                            if (digit < 0) {
                                throw new ParseException("\\u 转义不是十六进制（下标 " + (index + k) + "）");
                            }
                            code = (code << 4) | digit;
                        }
                        index += 4;
                        sb.append((char) code);
                        break;
                    default:
                        throw new ParseException("不认识的转义 \\" + escape + "（下标 " + index + "）");
                }
            }
        }

        /**
         * 读数字：整数给 Long，带小数点/指数给 Double。
         *
         * @return 数字
         * @throws ParseException 不是合法数字
         */
        private Object readNumber() throws ParseException {
            int start = index;
            if (!atEnd() && (text.charAt(index) == '-' || text.charAt(index) == '+')) index++;
            boolean fractional = false;
            while (!atEnd()) {
                char c = text.charAt(index);
                if (c >= '0' && c <= '9') {
                    index++;
                    continue;
                }
                if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    fractional = fractional || c == '.' || c == 'e' || c == 'E';
                    index++;
                    continue;
                }
                break;
            }
            String token = text.substring(start, index);
            if (token.isEmpty() || "-".equals(token) || "+".equals(token)) {
                throw new ParseException("期望一个值，读到 '" + (atEnd() ? "EOF" : String.valueOf(text.charAt(index)))
                        + "'（下标 " + start + "）");
            }
            try {
                if (!fractional) {
                    return Long.valueOf(token);
                }
                return Double.valueOf(token);
            } catch (NumberFormatException bad) {
                // 超出 long 范围的整数也落到这里；按 double 处理，与 JS 的 Number 一致
                try {
                    return Double.valueOf(token);
                } catch (NumberFormatException worse) {
                    throw new ParseException("不是合法数字：'" + token + "'（下标 " + start + "）");
                }
            }
        }

        private void expect(String literal) throws ParseException {
            if (!text.startsWith(literal, index)) {
                throw new ParseException("期望 '" + literal + "'（下标 " + index + "）");
            }
            index += literal.length();
        }
    }
}
