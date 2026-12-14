package com.inspur.beichen.alert;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 分组器：按 groupBy 聚合、收敛维度取代分组维度、等待/间隔定时与代际窗口。 */
class GrouperTest {

    private static AlertEvent event(String ruleId, String name, String node, String severity) {
        return AlertEvent.builder().ruleId(ruleId).ruleName(name).node(node)
                .severity(severity).state("firing").startsAt(1_000).build();
    }

    @Test
    void groupsByLabelAndFlushesAfterWait() {
        List<List<AlertEvent>> flushed = new ArrayList<>();
        Grouper g = new Grouper(List.of("name"), 30_000, 60_000, flushed::add);

        g.add(event("r1", "CPU 高", "n1", "warning"), 0);
        g.add(event("r1", "CPU 高", "n2", "warning"), 10_000);

        g.flushDue(0);
        g.flushDue(29_999);
        assertTrue(flushed.isEmpty());

        g.flushDue(30_000);
        assertEquals(1, flushed.size());
        assertEquals(2, flushed.get(0).size());

        g.flushDue(60_000);
        assertEquals(1, flushed.size(), "空组不重复发送");
    }

    @Test
    void intervalFlushesSubsequentBatches() {
        List<List<AlertEvent>> flushed = new ArrayList<>();
        Grouper g = new Grouper(List.of("name"), 30_000, 60_000, flushed::add);
        g.add(event("r1", "CPU 高", "n1", "warning"), 0);

        g.flushDue(30_000);
        g.add(event("r1", "CPU 高", "n2", "warning"), 40_000);
        g.flushDue(89_999);
        assertEquals(1, flushed.size());

        g.flushDue(90_000);
        assertEquals(2, flushed.size());
        assertEquals(1, flushed.get(1).size());
    }

    @Test
    void convergeDimensionReplacesGroupBy() {
        List<List<AlertEvent>> flushed = new ArrayList<>();
        Grouper g = new Grouper(List.of("name", "host"), 30_000, 60_000, flushed::add);
        g.setConverge(true, List.of("rule", "severity"), 600_000);

        g.add(event("r1", "CPU 高", "n1", "warning"), 0);
        g.add(event("r1", "内存高", "n2", "warning"), 10_000);
        g.flushDue(30_000);

        assertEquals(1, flushed.size(), "同规则同级别跨节点合并为一组");
        assertEquals(2, flushed.get(0).size());
    }

    @Test
    void convergeWindowStartsNewGeneration() {
        List<List<AlertEvent>> flushed = new ArrayList<>();
        Grouper g = new Grouper(List.of("name"), 30_000, 60_000, flushed::add);
        g.setConverge(true, List.of("rule"), 120_000);

        g.add(event("r1", "CPU 高", "n1", "warning"), 0);
        g.flushDue(30_000);
        g.add(event("r1", "CPU 高", "n2", "warning"), 130_000);
        g.flushDue(160_000);

        assertEquals(2, flushed.size());
        assertEquals(1, flushed.get(1).size());
    }

    @Test
    void disabledConvergeUsesGroupByKey() {
        Grouper g = new Grouper(List.of("name", "host"), 30_000, 60_000, list -> { });
        g.setConverge(false, List.of("rule"), 600_000);
        String key = g.key(event("r1", "CPU 高", "n1", "warning"));
        assertEquals("name=CPU 高|host=n1|", key);
        assertEquals(key, g.clusterKey(event("r1", "CPU 高", "n1", "warning")));
    }
}
