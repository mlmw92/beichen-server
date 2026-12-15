package com.inspur.beichen.inspect;

import com.inspur.beichen.auth.AuthFilter;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 周期化巡检接口。
 *
 * <p>与 {@code POST /api/v1/inspect/runs} 的分工：那个是「现在跑一次」，这里是「以后每隔一段时间
 * 自动跑一次」。手动「立即执行」也走调度器同一入口，因此「上次运行」的口径一致。</p>
 */
@RestController
public class InspectScheduleController {

    /** 周期巡检调度器。 */
    private final InspectScheduler scheduler;

    /** 创建 InspectScheduleController 实例，接收InspectScheduler。 */
    public InspectScheduleController(InspectScheduler scheduler) {
        this.scheduler = scheduler;
    }

    /** 返回周期巡检配置与调度现状。 */
    @GetMapping("/api/v1/inspect/schedule")
    @RequirePermission("inspect:read")
    public ResponseEntity<?> status() {
        return ResponseEntity.ok(statusView(scheduler.status()));
    }

    /** 保存周期巡检配置（范围由服务端按当前身份折算覆盖）。 */
    @PutMapping("/api/v1/inspect/schedule")
    @RequirePermission("inspect:run")
    public ResponseEntity<?> save(@RequestBody(required = false) InspectScheduleConfig body,
                                  @RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                  AuthPrincipal principal) {
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "请求体不能为空"));
        }
        if (principal == null) {
            return ResponseEntity.status(403).body(Map.of("error", "无法折算当前身份的范围，请重新登录后再保存"));
        }
        // 范围只能由服务端按身份折算：请求体里带的 scope 一律覆盖掉。
        body.scope = scheduler.scopeOf(principal);
        scheduler.save(body, principal.username());
        return ResponseEntity.ok(statusView(scheduler.status()));
    }

    /** 立即执行一次周期巡检（失败返回 502 并附运行信息）。 */
    @PostMapping("/api/v1/inspect/schedule/run")
    @RequirePermission("inspect:run")
    public ResponseEntity<?> run(@RequestAttribute(value = AuthFilter.PRINCIPAL_ATTR, required = false)
                                 AuthPrincipal principal) {
        InspectScheduleRun run = scheduler.runNow(principal == null ? "" : principal.username(), true);
        if (run.error() != null && !run.error().isEmpty()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("run", runView(run));
            body.put("error", run.error());
            return ResponseEntity.status(502).body(body);
        }
        return ResponseEntity.ok(runView(run));
    }

    /** 调度现状对外视图。 */
    private static Map<String, Object> statusView(InspectScheduleStatus status) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("config", configView(status.config()));
        if (status.last() != null) {
            body.put("last", runView(status.last()));
        }
        body.put("nextAt", status.nextAt());
        return body;
    }

    /** 巡检配置对外视图。 */
    private static Map<String, Object> configView(InspectScheduleConfig cfg) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enabled", cfg.enabled);
        view.put("intervalHours", cfg.intervalHours);
        view.put("type", cfg.type == null ? "" : cfg.type);
        view.put("node", cfg.node == null ? "" : cfg.node);
        view.put("keyword", cfg.keyword == null ? "" : cfg.keyword);
        view.put("fields", cfg.fields);
        view.put("scope", scopeView(cfg.scope));
        view.put("lastRunAt", cfg.lastRunAt);
        view.put("lastRunId", cfg.lastRunId);
        view.put("lastManual", cfg.lastManual);
        view.put("lastError", cfg.lastError);
        view.put("lastChangedBy", cfg.lastChangedBy);
        view.put("lastChangedAt", cfg.lastChangedAt);
        return view;
    }

    /** 范围快照对外视图（null 清单输出空数组）。 */
    private static Map<String, Object> scopeView(ScopeSnapshot scope) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("nodeMode", scope.nodeMode);
        view.put("nodes", scope.nodes == null ? List.of() : scope.nodes);
        view.put("assetMode", scope.assetMode);
        List<Map<String, Object>> labels = new ArrayList<>();
        if (scope.labels != null) {
            for (ScopeLabel l : scope.labels) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("key", l.key());
                item.put("value", l.value());
                labels.add(item);
            }
        }
        view.put("labels", labels);
        return view;
    }

    /** 周期巡检执行结果对外视图。 */
    private static Map<String, Object> runView(InspectScheduleRun run) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("at", run.at());
        view.put("runId", run.runId());
        view.put("error", run.error());
        view.put("manual", run.manual());
        view.put("actor", run.actor());
        view.put("assets", run.assets());
        view.put("findings", run.findings());
        view.put("truncated", run.truncated());
        return view;
    }
}
