package com.inspur.beichen.alert;

import com.inspur.beichen.ingest.ReportPayload;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 安全事件队列：按节点保存待告警事件，按事件 ID 去重，处理后可移除。 */
class SecurityEventQueueTest {

    private ReportPayload.SecurityEvent event(String node, String id, String category) {
        ReportPayload.SecurityEvent e = new ReportPayload.SecurityEvent();
        e.node = node;
        e.id = id;
        e.category = category;
        return e;
    }

    @Test
    void keepsEventsPerNodeAndDeduplicatesById() {
        SecurityEventQueue queue = new SecurityEventQueue();
        queue.add(List.of(event("n1", "e1", "ssh_bruteforce"), event("n1", "e1", "ssh_bruteforce"),
                event("n1", "e2", "fim"), event("n2", "e3", "fim")));

        assertEquals(List.of("e1", "e2"), queue.eventsFor("n1").stream()
                .map(e -> e.id).toList());
        assertEquals(List.of("e3"), queue.eventsFor("n2").stream()
                .map(e -> e.id).toList());
    }

    @Test
    void ignoresEventsWithoutNodeOrId() {
        SecurityEventQueue queue = new SecurityEventQueue();
        queue.add(java.util.Arrays.asList(event("", "e1", "fim"), event("n1", "", "fim"), null));
        assertTrue(queue.eventsFor("n1").isEmpty());
    }

    @Test
    void removesProcessedEvents() {
        SecurityEventQueue queue = new SecurityEventQueue();
        queue.add(List.of(event("n1", "e1", "fim"), event("n1", "e2", "fim")));

        queue.remove("n1", "e1");

        assertEquals(List.of("e2"), queue.eventsFor("n1").stream()
                .map(e -> e.id).toList());
    }
}
