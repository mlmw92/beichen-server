package com.inspur.beichen.dial;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.ingest.Metric;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 拨测调度：独立 interval、失败防抖、恢复与证书告警回调、指标写入。 */
class DialSchedulerTest {

    private DialTaskStore store;

    @BeforeEach
    void setUp() {
        store = new DialTaskStore(new ConfigDocumentStore(TestDb.newJdbc()));
    }

    private static DialTask task(String id, String type, int interval, int threshold) {
        return new DialTask(id, "站点-" + id, type, "127.0.0.1", interval, 2, threshold,
                true, false, "warning", List.of("email"), 0, 0);
    }

    @Test
    void newTaskRunsImmediatelyThenRespectsInterval() {
        store.create(task("dt-a", "http", 30, 3));
        AtomicInteger calls = new AtomicInteger();
        DialScheduler scheduler = new DialScheduler(store, t -> {
            calls.incrementAndGet();
            return DialResult.up(t.id(), 5.0);
        }, metrics -> {
        });

        scheduler.runDue(1_000);
        assertEquals(1, calls.get(), "新任务立即执行");
        scheduler.runDue(1_000 + 29_000);
        assertEquals(1, calls.get(), "未到间隔不执行");
        scheduler.runDue(1_000 + 30_000);
        assertEquals(2, calls.get(), "到点执行");
    }

    @Test
    void intervalChangeRunsImmediately() {
        DialTask created = store.create(task("dt-a", "http", 30, 3));
        AtomicInteger calls = new AtomicInteger();
        DialScheduler scheduler = new DialScheduler(store, t -> {
            calls.incrementAndGet();
            return DialResult.up(t.id(), 5.0);
        }, metrics -> {
        });
        scheduler.runDue(1_000);
        assertEquals(1, calls.get());

        store.update(new DialTask(created.id(), created.name(), created.type(), created.target(),
                10, 2, 3, true, false, "warning", List.of(), 0, 0));
        scheduler.runDue(2_000);

        assertEquals(2, calls.get(), "interval 变更立即执行");
    }

    @Test
    void disabledTaskClearsStateAndReenableStartsFresh() {
        DialTask created = store.create(task("dt-a", "http", 10, 2));
        FakeSink sink = new FakeSink();
        boolean[] down = {true};
        DialScheduler scheduler = new DialScheduler(store, t ->
                down[0] ? DialResult.down(t.id(), 1, "refused") : DialResult.up(t.id(), 1), m -> {
        });
        scheduler.setSink(sink);
        scheduler.runDue(1_000);
        assertEquals(1, sink.reconciled.size(), "每轮把任务快照交给告警侧对账");

        DialTask disabled = new DialTask(created.id(), created.name(), created.type(), created.target(),
                10, 2, 2, false, false, "warning", List.of(), 0, 0);
        store.update(disabled);
        scheduler.runDue(11_000);
        assertEquals(0, sink.dialAlerts.size(), "禁用任务不执行也不告警");

        store.update(new DialTask(created.id(), created.name(), created.type(), created.target(),
                10, 2, 2, true, false, "warning", List.of(), 0, 0));
        down[0] = false;
        scheduler.runDue(12_000);
        assertEquals(1, sink.successReconciles.size(), "重新启用后立即执行成功对账");
    }

    @Test
    void failureDebounceTriggersOnceAndRecovers() {
        store.create(task("dt-a", "http", 10, 2));
        FakeSink sink = new FakeSink();
        boolean[] down = {true};
        DialScheduler scheduler = new DialScheduler(store, t ->
                down[0] ? DialResult.down(t.id(), 1, "连接拒绝") : DialResult.up(t.id(), 1), m -> {
        });
        scheduler.setSink(sink);

        scheduler.runDue(1_000);
        assertTrue(sink.dialAlerts.isEmpty(), "未达阈值不告警");
        scheduler.runDue(11_000);
        assertEquals(1, sink.dialAlerts.size(), "达到阈值触发故障");
        assertEquals(Boolean.FALSE, sink.dialAlerts.get(0));
        scheduler.runDue(21_000);
        assertEquals(1, sink.dialAlerts.size(), "故障未恢复不重复触发");

        down[0] = false;
        scheduler.runDue(31_000);
        assertEquals(2, sink.dialAlerts.size(), "恢复立即通知");
        assertEquals(Boolean.TRUE, sink.dialAlerts.get(1));
        scheduler.runDue(41_000);
        assertEquals(2, sink.dialAlerts.size());
    }

    @Test
    void defaultFailThresholdIsThree() {
        store.create(task("dt-a", "http", 10, 0));
        FakeSink sink = new FakeSink();
        DialScheduler scheduler = new DialScheduler(store,
                t -> DialResult.down(t.id(), 1, "refused"), m -> {
        });
        scheduler.setSink(sink);

        scheduler.runDue(1_000);
        scheduler.runDue(11_000);
        assertTrue(sink.dialAlerts.isEmpty());
        scheduler.runDue(21_000);
        assertEquals(1, sink.dialAlerts.size());
    }

    @Test
    void successWithoutFiringReconcilesStaleAlerts() {
        store.create(task("dt-a", "http", 10, 2));
        FakeSink sink = new FakeSink();
        DialScheduler scheduler = new DialScheduler(store,
                t -> DialResult.up(t.id(), 1), m -> {
        });
        scheduler.setSink(sink);

        scheduler.runDue(1_000);

        assertTrue(sink.dialAlerts.isEmpty());
        assertEquals(1, sink.successReconciles.size());
        assertEquals("dt-a", sink.successReconciles.get(0));
    }

    @Test
    void certAlertOnlyForHttpsWithCertificate() {
        store.create(task("dt-https", "https", 10, 3));
        store.create(task("dt-http", "http", 10, 3));
        FakeSink sink = new FakeSink();
        DialScheduler scheduler = new DialScheduler(store, t ->
                new DialResult(t.id(), true, 3.0, 5.5, 1_800_000_000_000L, 200, ""), m -> {
        });
        scheduler.setSink(sink);

        scheduler.runDue(1_000);

        assertEquals(1, sink.certAlerts.size(), "仅 HTTPS 且解析到证书时发证书告警回调");
        assertEquals("dt-https", sink.certAlerts.get(0).id());
    }

    @Test
    void writesMetricsAndRecordsLastResult() {
        store.create(task("dt-a", "https", 10, 3));
        List<Metric> written = new ArrayList<>();
        DialResult result = new DialResult("dt-a", true, 8.0, 20.0, 1_800_000_000_000L, 200, "");
        DialScheduler scheduler = new DialScheduler(store, t -> result, written::addAll);

        scheduler.runDue(1_000);

        assertEquals(result, store.lastResults().get("dt-a"));
        assertEquals(3, written.size());
        assertEquals("dial_test_up", written.get(0).name);
        assertEquals("dt-a", store.lastResults().keySet().iterator().next());
        assertEquals(1_000L, written.get(0).timestamp);
        assertEquals("站点-dt-a", written.get(0).labels.get("name"));
    }

    @Test
    void moduleGateSkipsAutomaticTickOnly() {
        store.create(task("dt-a", "http", 10, 2));
        AtomicInteger calls = new AtomicInteger();
        DialScheduler scheduler = new DialScheduler(store, t -> {
            calls.incrementAndGet();
            return DialResult.up(t.id(), 1.0);
        }, metrics -> {
        });
        // 关闭拨测页面或所属监控域：自动调度跳过
        scheduler.setModuleGate(key -> key.equals("dialtest"));
        scheduler.tick();
        assertEquals(0, calls.get(), "模块关闭时自动调度跳过");

        // 直接执行（手动/立即执行路径）不受模块开关影响
        scheduler.runDue(1_000);
        assertEquals(1, calls.get(), "手动执行不受模块开关影响");

        // 所属域关闭同样跳过自动调度
        scheduler.setModuleGate(key -> key.equals("monitoring"));
        scheduler.tick();
        assertEquals(1, calls.get(), "所属域关闭时自动调度跳过");

        // 重新开启后自动调度恢复
        scheduler.setModuleGate(key -> false);
        scheduler.tick();
        assertEquals(2, calls.get(), "模块开启后自动调度恢复");
    }

    private static final class FakeSink implements DialAlertSink {
        final List<Boolean> dialAlerts = new ArrayList<>();
        final List<DialTask> certAlerts = new ArrayList<>();
        final List<List<DialTask>> reconciled = new ArrayList<>();
        final List<String> successReconciles = new ArrayList<>();

        @Override
        public void emitDialAlert(DialTask task, DialResult result, boolean up) {
            dialAlerts.add(up);
        }

        @Override
        public void emitCertAlert(DialTask task, DialResult result) {
            certAlerts.add(task);
        }

        @Override
        public void reconcileTasks(List<DialTask> tasks) {
            reconciled.add(tasks);
        }

        @Override
        public void reconcileSuccess(DialTask task, DialResult result) {
            successReconciles.add(task.id());
        }
    }
}
