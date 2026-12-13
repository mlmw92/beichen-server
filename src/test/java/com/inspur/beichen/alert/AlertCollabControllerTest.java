package com.inspur.beichen.alert;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 告警协作处置接口：认领/关闭/重开/评论、校验、资源范围与待处理视图联动。 */
class AlertCollabControllerTest {

    private final NodeRegistry nodes = new NodeRegistry(new MemoryNodeStore());
    private final AuthPrincipal admin = AuthPrincipal.superAdmin("ops1");
    private AckStore acks;
    private AlertCollabController controller;

    @BeforeEach
    void setUp() {
        acks = new AckStore(TestDb.newJdbc());
        registerNode("n1", "prod");
        registerNode("n2", "other");
        controller = new AlertCollabController(acks, nodes);
    }

    private void registerNode(String hostname, String group) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        nodes.register(p);
    }

    private AlertCollabController.ActionRequest body(String host, String extraAssignee,
                                                     String reason, String comment) {
        return new AlertCollabController.ActionRequest("CPU 高", host, "cpu_usage", 1000L,
                extraAssignee, reason, comment);
    }

    private AckInfo ackOf(ResponseEntity<?> response) {
        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals("ok", body.get("status"));
        return (AckInfo) body.get("ack");
    }

    @Test
    void fullFlowAckCloseReopenComment() {
        AckInfo ack = ackOf(controller.ack(body("n1", "ops2", null, "我先看"), admin));
        assertEquals("ack", ack.status);
        assertEquals("ops2", ack.assignee);
        assertEquals(1, ack.comments.size());

        AckInfo closed = ackOf(controller.close(body("n1", null, "误报", null), admin));
        assertEquals("closed", closed.status);
        assertEquals("误报", closed.closeReason);
        assertEquals(1, closed.comments.size());

        AckInfo reopened = ackOf(controller.reopen(body("n1", null, null, null), admin));
        assertEquals("pending", reopened.status);
        assertEquals("", reopened.assignee);
        assertEquals(1, reopened.comments.size());

        AckInfo commented = ackOf(controller.comment(body("n1", null, null, "已升级内核"), admin));
        assertEquals(2, commented.comments.size());
        assertEquals("已升级内核", commented.comments.get(1).text());
    }

    @Test
    void validatesRequiredFieldsAndEmptyComment() {
        assertEquals(400, controller.ack(null, admin).getStatusCode().value());
        assertEquals(400, controller.ack(new AlertCollabController.ActionRequest(
                "", "n1", "", 1000L, "", "", ""), admin).getStatusCode().value());
        assertEquals(400, controller.ack(new AlertCollabController.ActionRequest(
                "CPU 高", "n1", "", 0L, "", "", ""), admin).getStatusCode().value());
        assertEquals(400, controller.comment(body("n1", null, null, "   "), admin)
                .getStatusCode().value());
    }

    @Test
    void rejectsNodeOutsideScope() {
        AuthPrincipal limited = new AuthPrincipal("ops2", "ops2", List.of(),
                List.of("alerts:write"), Scope.restricted(List.of("prod")), 0);

        ResponseEntity<?> response = controller.ack(body("n2", null, null, null), limited);

        assertEquals(403, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals("无权访问该节点分组", body.get("error"));
        assertEquals("alerts:write", body.get("permission"));
        assertEquals("other", body.get("group"));
    }

    @Test
    void anonymousActorWhenAuthDisabled() {
        AckInfo ack = ackOf(controller.ack(body("n1", null, null, null), null));
        assertEquals("anonymous", ack.assignee);
        assertEquals("anonymous", ack.user);
    }

    @Test
    void acksListIsFilteredByScope() {
        controller.ack(body("n1", null, null, null), admin);
        controller.ack(body("n2", null, null, null), admin);
        AuthPrincipal limited = new AuthPrincipal("ops2", "ops2", List.of(),
                List.of("alerts:read"), Scope.restricted(List.of("prod")), 0);

        Map<String, Object> body = controller.acks(limited);

        @SuppressWarnings("unchecked")
        Map<String, AckInfo> map = (Map<String, AckInfo>) body.get("acks");
        assertEquals(1, map.size());
        assertTrue(map.keySet().iterator().next().contains("|n1|"));
    }

    static class MemoryNodeStore implements NodeStore {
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
