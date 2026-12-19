package com.inspur.beichen.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.inspur.beichen.config.ServerConfig;
import com.inspur.beichen.metrics.VmQueryClient;
import com.inspur.beichen.selfmon.SelfMonitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 就绪探针检查：校验时序库、状态库与告警评估循环三项关键依赖，
 * 任一失败返回 degraded（HTTP 503），供负载均衡摘除实例。
 */
public class ReadinessService {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(ReadinessService.class);
    /** 数据库探活超时（秒）。 */
    private static final int DB_VALID_TIMEOUT_SECONDS = 2;

    /** 时序库探活动作。 */
    @FunctionalInterface
    public interface VmProbe {
        /** 执行一次真实查询，失败抛出异常。 */
        void check() throws Exception;
    }

    /** 状态库探活动作。 */
    @FunctionalInterface
    public interface DbProbe {
        /** 执行一次连接校验，失败抛出异常。 */
        void check() throws Exception;
    }

    /** 单项检查结果（detail 为空时不序列化）。 */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public static class Check {
        /** 是否通过。 */
        public final boolean ok;
        /** 补充说明：成功时可为后端名，失败时为原因。 */
        public final String detail;

        /** 构造检查结果。 */
        public Check(boolean ok, String detail) {
            this.ok = ok;
            this.detail = detail;
        }
    }

    /**
     * 就绪检查结果。
     *
     * @param ready 是否全部通过
     * @param body  响应体（status/checks/version/uptimeSeconds）
     */
    public record Result(boolean ready, Map<String, Object> body) {
    }

    /** 时序库探活动作。 */
    private final VmProbe vmProbe;
    /** 状态库探活动作。 */
    private final DbProbe dbProbe;
    /** 时序库后端名（成功时作为 tsdb 检查的 detail）。 */
    private final String tsdbBackend;
    /** 自监控收集器（提供评估节拍与运行时长）。 */
    private final SelfMonitor monitor;
    /** 时钟源。 */
    private final LongSupplier clock;

    /** 测试与自定义探针用构造器。 */
    public ReadinessService(VmProbe vmProbe, DbProbe dbProbe, String tsdbBackend,
                            SelfMonitor monitor, LongSupplier clock) {
        this.vmProbe = vmProbe;
        this.dbProbe = dbProbe;
        this.tsdbBackend = tsdbBackend == null ? "" : tsdbBackend;
        this.monitor = monitor;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /**
     * 生产构造器：时序库做一次真实即时查询，状态库做带超时的连接校验。
     *
     * @param cfg     配置（取时序库后端名）
     * @param vm      时序库查询客户端
     * @param ds      状态库数据源
     * @param monitor 自监控收集器
     */
    public ReadinessService(ServerConfig cfg, VmQueryClient vm, DataSource ds, SelfMonitor monitor) {
        this(() -> vm.queryExpr("self_uptime_seconds"),
                () -> {
                    try (Connection conn = ds.getConnection()) {
                        if (!conn.isValid(DB_VALID_TIMEOUT_SECONDS)) {
                            throw new SQLException("连接无效");
                        }
                    }
                },
                cfg == null || cfg.tsdb() == null ? "" : cfg.tsdb().backend(),
                monitor,
                System::currentTimeMillis);
    }

    /** 执行全部就绪检查并组装响应体。 */
    public Result check() {
        Map<String, Check> checks = new LinkedHashMap<>();
        boolean ready = true;

        // 时序库：做一次真实查询；不可用时 Agent 上报会直接失败，属硬依赖
        try {
            vmProbe.check();
            checks.put("tsdb", new Check(true, tsdbBackend.isBlank() ? null : tsdbBackend));
        } catch (Exception e) {
            ready = false;
            checks.put("tsdb", new Check(false, "查询失败: " + message(e)));
        }

        // 状态库：硬依赖，失败时读接口只剩缓存、写接口已全部失败
        if (dbProbe != null) {
            try {
                dbProbe.check();
                checks.put("database", new Check(true, null));
            } catch (Exception e) {
                ready = false;
                checks.put("database", new Check(false, "连接失败: " + message(e)));
            }
        }

        // 告警引擎：启用后评估循环不应停摆；宽限期用进程运行时长，避免启动初期误判
        long uptimeSeconds = uptimeSeconds();
        if (monitor != null && monitor.evalIntervalSeconds() > 0) {
            SelfMonitor.Snapshot snap = monitor.snapshot();
            long limit = 3 * monitor.evalIntervalSeconds() + 5;
            if (snap.alert.evalTotal == 0 && uptimeSeconds > limit) {
                ready = false;
                checks.put("alertEngine", new Check(false,
                        "启动 " + uptimeSeconds + " 秒仍未完成首次评估"));
            } else if (snap.alert.evalAgeSeconds > limit) {
                ready = false;
                checks.put("alertEngine", new Check(false,
                        "评估已停摆 " + snap.alert.evalAgeSeconds + " 秒"));
            } else {
                checks.put("alertEngine", new Check(true, null));
            }
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", ready ? "ok" : "degraded");
        body.put("checks", checks);
        body.put("version", SystemController.VERSION);
        body.put("uptimeSeconds", uptimeSeconds);
        return new Result(ready, body);
    }

    /** 计算进程已运行秒数。 */
    private long uptimeSeconds() {
        if (monitor == null) {
            return 0;
        }
        return Math.max(0, (clock.getAsLong() - monitor.startedAt()) / 1000L);
    }

    /** 提取异常描述：优先 message，为空时用异常类名。 */
    private static String message(Exception e) {
        String msg = e.getMessage();
        return msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg;
    }
}
