package com.inspur.beichen.workbench;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.alert.AckStore;
import com.inspur.beichen.alert.AlertEvent;
import com.inspur.beichen.alert.AlertEventStore;
import com.inspur.beichen.approval.ApprovalConfig;
import com.inspur.beichen.approval.ApprovalConfigStore;
import com.inspur.beichen.approval.ApprovalRequest;
import com.inspur.beichen.approval.ApprovalStore;
import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.ingest.ReportPayload;
import com.inspur.beichen.metrics.RemoteWriteClient;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import com.inspur.beichen.web.ApiExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 值班台待办聚合：分段权限、范围过滤、审批启用与告警查询失败上报。 */
class WorkbenchControllerTest {

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private FakeEventStore events;
    private AckStore acks;
    private ApprovalStore approvals;
    private ApprovalConfigStore approvalConfig;
    private NodeRegistry nodes;
    private WorkbenchController controller;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ConfigDocumentStore docs = new ConfigDocumentStore(TestDb.newJdbc());
        approvals = new ApprovalStore(
                new ConfigDocumentPersister(docs, ApprovalStore.NAMESPACE, null, "json"), now::get);
        approvalConfig = new ApprovalConfigStore(
                new ConfigDocumentPersister(docs, ApprovalConfigStore.NAMESPACE, null, "json"));
        nodes = new NodeRegistry(new MemoryNodeStore());
        registerNode("web-01", "g1");
        registerNode("db-01", "g2");
        acks = new AckStore(TestDb.newJdbc());
        events = new FakeEventStore();
        controller = new WorkbenchController(events, acks, approvals, approvalConfig, nodes);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    private void registerNode(String hostname, String group) {
        ReportPayload p = new ReportPayload();
        p.node = hostname;
        p.group = group;
        p.ip = "10.0.0.1";
        nodes.register(p);
    }

    private void enableApproval() {
        ApprovalConfig cfg = ApprovalConfig.defaultConfig();
        cfg.enabled = true;
        approvalConfig.set(cfg);
    }

    private ApprovalRequest submit(String node, String requester, String title) {
        ApprovalRequest r = new ApprovalRequest();
        r.kind = ApprovalConfig.ENTRY_DEFENSE;
        r.node = node;
        r.title = title;
        r.requester = requester;
        r.reason = "测试";
        return approvals.create(r, 30 * 60_000L);
    }

    private static AlertEvent event(String id, String node, String instance, long startsAt) {
        return AlertEvent.builder().id(id).ruleId("r1").ruleName("cpu").node(node)
                .instance(instance).state("firing").severity("warning").message("CPU 高")
                .startsAt(startsAt).build();
    }

    private static AuthPrincipal principal(String user, boolean global, String... perms) {
        return new AuthPrincipal(user, user, List.of(), List.of(perms),
                global ? Scope.global() : Scope.restricted(List.of("g1")), 0);
    }

    private static MockHttpServletRequestBuilder request(AuthPrincipal p) {
        MockHttpServletRequestBuilder b = get("/api/v1/workbench/summary");
        if (p != null) {
            b.requestAttr(AuthFilter.PRINCIPAL_ATTR, p);
        }
        return b;
    }

    @Test
    void segmentsByPermission() throws Exception {
        events.active = List.of(event("e1", "web-01", "", 1000));

        // 只有 alerts:read：审批段必须 available=false 而不是 count=0
        mvc.perform(request(principal("alice", true, "alerts:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.todos.length()").value(2))
                .andExpect(jsonPath("$.todos[0].kind").value("alert"))
                .andExpect(jsonPath("$.todos[0].available").value(true))
                .andExpect(jsonPath("$.todos[0].count").value(1))
                .andExpect(jsonPath("$.todos[0].items[0].id").value("e1"))
                .andExpect(jsonPath("$.todos[0].items[0].title").value("cpu"))
                .andExpect(jsonPath("$.todos[0].items[0].node").value("web-01"))
                .andExpect(jsonPath("$.todos[0].items[0].severity").value("warning"))
                .andExpect(jsonPath("$.todos[0].items[0].createdAt").value(1000))
                .andExpect(jsonPath("$.todos[1].kind").value("approval"))
                .andExpect(jsonPath("$.todos[1].available").value(false))
                .andExpect(jsonPath("$.todos[1].count").value(0))
                .andExpect(jsonPath("$.todos[1].items.length()").value(0))
                .andExpect(jsonPath("$.errors.length()").value(0));

        // 只有 approval:read：不能被整条路由挡住，告警段 available=false
        enableApproval();
        mvc.perform(request(principal("alice", true, "approval:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.todos[0].available").value(false))
                .andExpect(jsonPath("$.todos[1].available").value(true));
    }

    @Test
    void nilPrincipalIsUnrestricted() throws Exception {
        events.active = List.of(event("e1", "web-01", "", 1000));
        enableApproval();
        submit("web-01", "bob", "封禁 10.0.0.9");

        mvc.perform(request(null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.todos[0].available").value(true))
                .andExpect(jsonPath("$.todos[0].count").value(1))
                .andExpect(jsonPath("$.todos[1].available").value(true))
                .andExpect(jsonPath("$.todos[1].count").value(1));
    }

    @Test
    void approvalDisabledIsUnavailable() throws Exception {
        events.active = List.of();
        // 默认审批配置 enabled=false
        mvc.perform(request(principal("alice", true, "alerts:read", "approval:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.todos[1].available").value(false));
    }

    @Test
    void approvalSegmentExcludesOwnAndOutOfScopeAndSystemLevelForRestricted() throws Exception {
        events.active = List.of();
        enableApproval();
        ApprovalRequest own = submit("web-01", "alice", "自己的单");
        ApprovalRequest visible = submit("web-01", "bob", "可见的单");
        submit("db-01", "bob", "越界的单");
        ApprovalRequest system = new ApprovalRequest();
        system.kind = ApprovalConfig.ENTRY_SYSTEM_UPGRADE;
        system.title = "系统升级";
        system.requester = "bob";
        approvals.create(system, 30 * 60_000L);

        // 受限用户 alice 只看 g1 分组，且排除自己提交的；系统级无目标节点不可见
        mvc.perform(request(principal("alice", false, "alerts:read", "approval:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.todos[1].count").value(1))
                .andExpect(jsonPath("$.todos[1].items[0].id").value(visible.id))
                .andExpect(jsonPath("$.todos[1].items[0].title").value("可见的单"))
                .andExpect(jsonPath("$.todos[1].items[0].node").value("web-01"));

        // 全局用户能看到系统级单，仍排除自己提交的
        mvc.perform(request(principal("alice", true, "alerts:read", "approval:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.todos[1].count").value(3))
                .andExpect(jsonPath("$.todos[1].items[0].id").value(system.id))
                .andExpect(jsonPath("$.todos[1].items[0].node").doesNotExist());
        assertNotEquals(own.id, visible.id);
    }

    @Test
    void alertSegmentFiltersHandledScopeAndLimitsItems() throws Exception {
        List<AlertEvent> list = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            // 时间递减，保持稳定顺序
            list.add(event("", "web-01", "i" + i, 10_000 - i));
        }
        list.add(event("e-other", "db-01", "", 20_000));
        events.active = list;
        acks.ack("cpu", "web-01", "i0", 10_000, "admin", null, "");

        mvc.perform(request(principal("alice", false, "alerts:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.todos[0].count").value(11))
                .andExpect(jsonPath("$.todos[0].items.length()").value(10))
                .andExpect(jsonPath("$.todos[0].items[0].id").value("r1|web-01|i1"))
                .andExpect(jsonPath("$.todos[0].items[0].node").value("web-01"));
    }

    @Test
    void alertQueryErrorReportedInErrors() throws Exception {
        events.error = new RuntimeException("tsdb down");

        mvc.perform(request(principal("alice", true, "alerts:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.todos.length()").value(2))
                .andExpect(jsonPath("$.todos[0].available").value(true))
                .andExpect(jsonPath("$.todos[0].count").value(0))
                .andExpect(jsonPath("$.errors.length()").value(1))
                .andExpect(jsonPath("$.errors[0].kind").value("alert"))
                .andExpect(jsonPath("$.errors[0].message").value("查询活跃告警失败"));
    }

    @Test
    void approvalSegmentExpiresOverdueBeforeListing() throws Exception {
        enableApproval();
        ApprovalRequest r = new ApprovalRequest();
        r.kind = ApprovalConfig.ENTRY_DEFENSE;
        r.node = "web-01";
        r.title = "超时单";
        r.requester = "bob";
        approvals.create(r, 1_000);
        now.addAndGet(5_000);

        mvc.perform(request(principal("alice", true, "alerts:read", "approval:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.todos[1].count").value(0));
        assertEquals(ApprovalStore.STATE_EXPIRED, approvals.get(r.id).state, "超时审批单落盘为 expired");
    }

    @Test
    void summaryRouteHasNoSpecificPermissionAnnotation() throws Exception {
        assertNull(WorkbenchController.class.getMethod("summary", AuthPrincipal.class)
                .getAnnotation(com.inspur.beichen.auth.RequirePermission.class));
    }

    /** 可控返回/报错的告警事件存储替身。 */
    static class FakeEventStore extends AlertEventStore {
        List<AlertEvent> active = List.of();
        RuntimeException error;

        FakeEventStore() {
            super(new RemoteWriteClient("http://localhost:1", "/write", 1),
                    new VmQueryClient("http://localhost:1", "/query", "/query_range", 1));
        }

        @Override
        public List<AlertEvent> activeWithError() {
            if (error != null) {
                throw error;
            }
            return active;
        }
    }

    /** 内存节点存储替身。 */
    static class MemoryNodeStore implements NodeStore {
        @Override
        public List<Node> loadAll() {
            return new ArrayList<>();
        }

        @Override
        public void upsert(Node node) {
        }

        @Override
        public void flushHeartbeats(List<Heartbeat> states) {
        }
    }
}
