package com.inspur.beichen.report;

import com.inspur.beichen.log.VictoriaLogsClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** ReportLogs 的生产实现：转述 VictoriaLogsClient.backendInfo() 的自述能力与存储现状。 */
public class VictoriaReportLogs implements ReportLogs {

    /** VictoriaLogs 客户端。 */
    private final VictoriaLogsClient logs;

    /** 构造适配器。 */
    public VictoriaReportLogs(VictoriaLogsClient logs) {
        this.logs = logs;
    }

    /** 读取 backendInfo() 并转换为报告侧能力模型；字段缺失时使用空默认值。 */
    @Override
    @SuppressWarnings("unchecked")
    public LogCapability capability() {
        Map<String, Object> info = logs.backendInfo();
        String backend = info.get("backend") == null ? "" : String.valueOf(info.get("backend"));
        Map<String, Object> caps = info.get("capabilities") instanceof Map<?, ?>
                ? (Map<String, Object>) info.get("capabilities") : Map.of();
        boolean fullText = Boolean.TRUE.equals(caps.get("fullTextIndex"));
        boolean fieldIndex = Boolean.TRUE.equals(caps.get("fieldIndex"));
        List<String> notes = new ArrayList<>();
        if (caps.get("notes") instanceof List<?> list) {
            for (Object o : list) {
                if (o != null) notes.add(String.valueOf(o));
            }
        }
        ScanBudget scanBudget = null;
        if (caps.get("scanBudget") instanceof Map<?, ?> sb) {
            long bytes = number(sb.get("bytes"));
            int lines = (int) number(sb.get("lines"));
            scanBudget = new ScanBudget(bytes, lines);
        }
        StorageStats storage = new StorageStats(0, 0, "", "", 0, false, "");
        if (info.get("storage") instanceof Map<?, ?> st) {
            storage = new StorageStats(
                    (int) number(st.get("sources")),
                    (int) number(st.get("nodes")),
                    str(st.get("oldestDay")),
                    str(st.get("newestDay")),
                    number(st.get("bytes")),
                    Boolean.TRUE.equals(st.get("truncated")),
                    str(st.get("probeError")));
        }
        return new LogCapability(backend, fullText, fieldIndex, notes, scanBudget, storage);
    }

    /** 把后端返回的数值对象安全转为 long，非数值返回 0。 */
    private static long number(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    /** 把对象转为字符串，null 返回空字符串。 */
    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
