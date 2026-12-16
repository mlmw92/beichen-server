package com.inspur.beichen.inspect;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.asset.Asset;
import com.inspur.beichen.asset.AssetStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import com.inspur.beichen.node.Node;
import com.inspur.beichen.node.NodeRegistry;
import com.inspur.beichen.node.NodeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 周期化巡检：配置持久化、到点执行、手动执行按点击者范围收窄。 */
class InspectSchedulerTest {

    private JdbcTemplate jdbc;
    private AssetStore assets;
    private InspectStore store;
    private InspectService service;
    private ConfigDocumentStore documents;
    private final AtomicLong now = new AtomicLong(1_800_000_000_000L);
    private final AuthPrincipal admin = AuthPrincipal.superAdmin("ops");
    private final AuthPrincipal limited;

    InspectSchedulerTest() {
        Scope scope = new Scope();
        scope.mode = Scope.RESTRICTED;
        scope.groups = List.of("g1");
        limited = new AuthPrincipal("dev", "dev", List.of(), List.of("inspect:run"), scope, 0);
    }

    @BeforeEach
    void setUp() {
        jdbc = TestDb.newJdbc();
        assets = new AssetStore(jdbc);
        store = new InspectStore(jdbc);
        documents = new ConfigDocumentStore(jdbc);
        NodeRegistry nodes = new NodeRegistry(new NodeStore() {
            @Override
            public List<Node> loadAll() {
                Node n = new Node();
                n.hostname = "web-01";
                n.group = "g1";
                return List.of(n);
            }

            @Override
            public void upsert(Node node) {
            }

            @Override
            public void flushHeartbeats(List<Heartbeat> states) {
            }
        });
        service = new InspectService(assets, store, nodes);
    }

    private InspectScheduler scheduler(java.util.function.Function<String, Optional<AuthPrincipal>> resolver) {
        return new InspectScheduler(service, documents, resolver, now::get);
    }

    private static java.util.function.Function<String, Optional<AuthPrincipal>> resolver(
            AuthPrincipal admin, AuthPrincipal limited) {
        return user -> {
            if (admin != null && admin.username().equals(user)) {
                return Optional.of(admin);
            }
            if (limited != null && limited.username().equals(user)) {
                return Optional.of(limited);
            }
            return Optional.empty();
        };
    }

    private static InspectScheduleConfig enabledConfig() {
        InspectScheduleConfig cfg = new InspectScheduleConfig();
        cfg.enabled = true;
        cfg.intervalHours = 1;
        cfg.scope = ScopeSnapshot.all();
        return cfg;
    }

    @Test
    void defaultsAreDisabledWithDailyInterval() {
        InspectScheduler s = scheduler(resolver(admin, limited));
        assertFalse(s.config().enabled);
        assertEquals(24, s.config().intervalHours);
    }

    @Test
    void savePersistsAndNormalizesIntervalAndFields() {
        InspectScheduler s = scheduler(resolver(admin, limited));
        InspectScheduleConfig cfg = enabledConfig();
        cfg.intervalHours = 0;
        cfg.fields = List.of(" ip ", "ip", "");
        cfg.scope = ScopeSnapshot.all();

        s.save(cfg, "ops");

        assertEquals(24, s.config().intervalHours);
        assertEquals(List.of("ip"), s.config().fields);
        assertEquals("ops", s.config().lastChangedBy);
        InspectScheduler reloaded = scheduler(resolver(admin, limited));
        assertTrue(reloaded.config().enabled);
        assertEquals(24, reloaded.config().intervalHours);
        assertEquals("ops", reloaded.config().lastChangedBy);
    }

    @Test
    void tickRunsWhenDueAndNotAgainImmediately() {
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));
        InspectScheduler s = scheduler(resolver(admin, limited));
        s.save(enabledConfig(), "ops");

        s.tick();

        assertTrue(s.config().lastRunId > 0, "到点应执行一次巡检");
        assertEquals("schedule", store.runs(1, null).get(0).actor());
        assertFalse(s.config().lastManual);
        long runId = s.config().lastRunId;

        now.addAndGet(60_000);
        s.tick();
        assertEquals(runId, s.config().lastRunId, "未到间隔不重复执行");
    }

    @Test
    void tickSkipsWhenDisabled() {
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));
        InspectScheduler s = scheduler(resolver(admin, limited));
        InspectScheduleConfig cfg = enabledConfig();
        cfg.enabled = false;
        s.save(cfg, "ops");

        s.tick();

        assertEquals(0, s.config().lastRunId);
        assertTrue(store.runs(10, null).isEmpty());
    }

    @Test
    void manualRunUsesClickerScopeNotSavedScope() {
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-02", "web-02", "web-02",
                Map.of("ip", "10.0.0.2"));
        InspectScheduler s = scheduler(resolver(admin, limited));
        s.save(enabledConfig(), "ops");

        InspectScheduleRun run = s.runNow("dev", true);

        assertEquals("dev", run.actor());
        assertTrue(run.manual());
        assertTrue(run.error().isEmpty(), "成功时 error 为空");
        assertEquals(1, run.assets(), "手动执行再与点击者当前范围取交集");
    }

    @Test
    void unknownOwnerRefusesToRun() {
        InspectScheduler s = scheduler(resolver(admin, limited));
        InspectScheduleConfig cfg = enabledConfig();
        s.save(cfg, "ops");

        InspectScheduler ghost = scheduler(resolver(null, null));
        InspectScheduleRun run = ghost.runNow("", false);

        assertNotNull(run.error());
        assertTrue(run.error().contains("范围来源身份"));
        assertTrue(store.runs(10, null).isEmpty(), "拒绝执行时不产出 0 资产记录");
    }

    @Test
    void narrowedToEmptyScopeRefusesToRun() {
        // 保存者 ops 当前只可见 web-01，而配置快照里的 web-02 已不在其范围内 → 交集为空。
        AuthPrincipal opsLimited = new AuthPrincipal("ops", "ops", List.of(), List.of("inspect:run"),
                limited.scope(), 0);
        InspectScheduler s = scheduler(user -> "ops".equals(user)
                ? Optional.of(opsLimited) : Optional.empty());
        InspectScheduleConfig cfg = enabledConfig();
        cfg.scope = ScopeSnapshot.limitedNodes(List.of("web-02"));
        s.save(cfg, "ops");

        InspectScheduleRun run = s.runNow("", false);

        assertNotNull(run.error());
        assertTrue(run.error().contains("范围已收窄为空"));
    }

    @Test
    void moduleGateSkipsAutomaticTickOnly() {
        assets.upsertDiscovered(AssetStore.TYPE_HOST, "web-01", "web-01", "web-01",
                Map.of("ip", "10.0.0.1"));
        InspectScheduler s = scheduler(resolver(admin, limited));
        s.save(enabledConfig(), "ops");
        s.setModuleGate(key -> key.equals("inspect"));

        s.tick();
        assertEquals(0, s.config().lastRunId, "模块关闭时自动巡检跳过");

        InspectScheduleRun manual = s.runNow("ops", true);
        assertTrue(manual.error().isEmpty(), "手动巡检不受模块开关影响");
        assertTrue(manual.manual());
        long runId = s.config().lastRunId;

        // 所属域关闭同样跳过自动巡检
        now.addAndGet(2 * 3_600_000L);
        s.setModuleGate(key -> key.equals("assets"));
        s.tick();
        assertEquals(runId, s.config().lastRunId, "所属域关闭时自动巡检跳过");

        // 重新开启后恢复自动巡检
        s.setModuleGate(key -> false);
        s.tick();
        assertNotEquals(runId, s.config().lastRunId, "模块开启后自动巡检恢复");
    }

    @Test
    void statusReportsNextRunOnlyWhenEnabled() {
        InspectScheduler s = scheduler(resolver(admin, limited));
        s.save(enabledConfig(), "ops");
        s.tick();

        InspectScheduleStatus status = s.status();
        assertNotNull(status.last());
        assertEquals(s.config().lastRunAt + 3_600_000L, status.nextAt());

        InspectScheduleConfig off = enabledConfig();
        off.enabled = false;
        s.save(off, "ops");
        assertEquals(0, s.status().nextAt());
    }
}
