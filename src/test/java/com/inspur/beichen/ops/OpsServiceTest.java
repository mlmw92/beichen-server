package com.inspur.beichen.ops;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OpsServiceTest {

    private OpsService ops;
    private OpsController controller;
    private NodeRegistry nodes;

    @BeforeEach
    void setUp() {
        ops = new OpsService(new OpsStore(TestDb.newJdbc()));
        nodes = new NodeRegistry(new MemoryStore());
        register("h1");
        register("h2");
        controller = new OpsController(ops, nodes);
        ops.saveCaps("h1", List.of("svc.status", "node.diagnostics"));
        ops.saveCaps("h2", List.of("svc.status"));
    }

    @Test
    void createTakeResultAndQuery() {
        var created = controller.create(new OpsController.CreateTaskRequest(
                "h1", "svc.status", Map.of("unit", "nginx.service"), "排查"), admin(), request());
        assertEquals(201, created.getStatusCode().value());
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) created.getBody();
        OpsTask task = (OpsTask) body.get("task");
        assertEquals("查询服务状态", task.title);
        assertEquals(Boolean.TRUE, task.readOnly);
        assertEquals(OpsState.QUEUED, task.state);

        OpsTask delivered = ops.take("h1", List.of("svc.status"));
        assertNotNull(delivered);
        assertEquals(OpsState.DELIVERED, ops.store().get(delivered.id).state);

        ops.applyResult(new OpsStore.OpsResult(delivered.id, "running", "执行中", null, null, 1, 0));
        assertEquals(OpsState.RUNNING, ops.store().get(delivered.id).state);
        ops.applyResult(new OpsStore.OpsResult(delivered.id, "succeeded", "ok",
                Map.of("status", "active"), null, 2, 150));
        OpsTask done = ops.store().get(delivered.id);
        assertEquals(OpsState.SUCCEEDED, done.state);
        assertEquals("active", done.data.get("status"));
        assertTrue(done.doneAt > 0);

        // 终态后的重复回执不应改写结果
        ops.applyResult(new OpsStore.OpsResult(delivered.id, "failed", "late", null, null, 3, 0));
        assertEquals(OpsState.SUCCEEDED, ops.store().get(delivered.id).state);
    }

    @Test
    void rejectsUnsupportedActionAndInvalidParams() {
        var unsupported = controller.create(new OpsController.CreateTaskRequest(
                "h2", "node.diagnostics", Map.of(), ""), admin(), request());
        assertEquals(409, unsupported.getStatusCode().value());

        var badUnit = controller.create(new OpsController.CreateTaskRequest(
                "h1", "svc.status", Map.of("unit", "nginx"), ""), admin(), request());
        assertEquals(400, badUnit.getStatusCode().value());
    }

    @Test
    void batchReportsPerNodeAndCancelsWholeBatch() {
        var created = controller.createBatch(new OpsController.CreateBatchRequest(
                List.of("h1", "h2"), "svc.status", Map.of("unit", "nginx.service"), ""), admin(), request());
        assertEquals(201, created.getStatusCode().value());
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) created.getBody();
        @SuppressWarnings("unchecked")
        var batch = (Map<String, Object>) body.get("batch");
        assertEquals(2, batch.get("created"));
        assertEquals(0, batch.get("failed"));
        String batchId = (String) batch.get("batchId");

        var cancelled = controller.cancel(new OpsController.CancelRequest(List.of(), batchId), admin());
        assertEquals(200, cancelled.getStatusCode().value());
        @SuppressWarnings("unchecked")
        var cancelBody = (Map<String, Object>) cancelled.getBody();
        @SuppressWarnings("unchecked")
        var result = (Map<String, Object>) cancelBody.get("result");
        assertEquals(2, result.get("cancelled"));
        assertEquals(0, result.get("failed"));
        assertEquals(2, ops.store().list(10, null, null, null, batchId).stream()
                .filter(t -> OpsState.CANCELLED.equals(t.state)).count());
    }

    @Test
    void deleteOnlyTerminalTasks() {
        OpsTask t = ops.create("h1", "svc.status", Map.of("unit", "nginx.service"), "admin", "127.0.0.1", "");

        var active = controller.delete(t.id, admin());
        assertEquals(409, active.getStatusCode().value());

        ops.store().cancel(t.id, "admin");
        var deleted = controller.delete(t.id, admin());
        assertEquals(200, deleted.getStatusCode().value());
        assertNull(ops.store().get(t.id));
    }

    @Test
    void expiresRunningTasksAfterTtl() {
        OpsTask t = ops.create("h1", "svc.status", Map.of("unit", "nginx.service"), "admin", "127.0.0.1", "");
        OpsTask stored = ops.store().get(t.id);
        stored.expireAt = System.currentTimeMillis() - 1;
        ops.store().save(stored);

        ops.store().expireOverdue();

        OpsTask expired = ops.store().get(t.id);
        assertEquals(OpsState.EXPIRED, expired.state);
        assertTrue(expired.message.contains("超时"));
    }

    private void register(String name) {
        ReportPayload p = new ReportPayload();
        p.node = name;
        p.group = "default";
        nodes.register(p);
    }

    private static AuthPrincipal admin() {
        return AuthPrincipal.superAdmin("admin");
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("127.0.0.1");
        return r;
    }

    private static final class MemoryStore implements NodeStore {
        @Override
        public List<com.inspur.beichen.node.Node> loadAll() {
            return List.of();
        }

        @Override
        public void upsert(com.inspur.beichen.node.Node node) {
        }

        @Override
        public void flushHeartbeats(List<Heartbeat> states) {
        }
    }
}
