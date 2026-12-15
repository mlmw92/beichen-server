package com.inspur.beichen.alert;

import com.inspur.beichen.ingest.ReportPayload;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 安全事件待告警队列：按节点保存 Agent 上报的事件，按事件 ID 去重。
 *
 * <p>安全事件是事件型而非状态型，由上报入队、评估循环按规则消费，
 * 与周期采集的指标评估是两条路径。</p>
 */
public class SecurityEventQueue {

    /** 节点 -> 待处理安全事件列表。 */
    private final Map<String, List<ReportPayload.SecurityEvent>> byNode = new LinkedHashMap<>();

    /** 入队；节点或事件 ID 为空的事件丢弃，同节点同 ID 只保留一条。 */
    public synchronized void add(List<ReportPayload.SecurityEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        for (ReportPayload.SecurityEvent event : events) {
            if (event == null || event.node == null || event.node.isBlank()
                    || event.id == null || event.id.isBlank()) {
                continue;
            }
            List<ReportPayload.SecurityEvent> current =
                    byNode.computeIfAbsent(event.node, k -> new ArrayList<>());
            boolean duplicate = false;
            for (ReportPayload.SecurityEvent old : current) {
                if (event.id.equals(old.id)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                current.add(event);
            }
        }
    }

    /** 返回该节点的待处理事件快照，调用方遍历时可安全移除。 */
    public synchronized List<ReportPayload.SecurityEvent> eventsFor(String node) {
        List<ReportPayload.SecurityEvent> current = byNode.get(node);
        return current == null ? List.of() : new ArrayList<>(current);
    }

    /** 移除已处理的事件；节点队列为空时一并清理，避免长期占用内存。 */
    public synchronized void remove(String node, String eventId) {
        List<ReportPayload.SecurityEvent> current = byNode.get(node);
        if (current == null) {
            return;
        }
        current.removeIf(e -> eventId.equals(e.id));
        if (current.isEmpty()) {
            byNode.remove(node);
        }
    }
}
