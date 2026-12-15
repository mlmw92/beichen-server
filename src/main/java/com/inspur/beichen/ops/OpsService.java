package com.inspur.beichen.ops;

import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;

@Service
public class OpsService {

    public static class UnsupportedActionException extends RuntimeException {
        public UnsupportedActionException(String message) {
            super(message);
        }
    }

    public static class NotTerminalException extends RuntimeException {
        public NotTerminalException(String message) {
            super(message);
        }
    }

    public record BatchItem(String node, String taskId, String state, boolean ok, String error) {
    }

    public record BatchResult(String batchId, String kind, int total, int created, int failed,
                              List<BatchItem> items) {
    }

    public record CancelItem(String id, String node, boolean ok, String state, String error) {
    }

    public record CancelResult(int cancelled, int failed, List<CancelItem> items) {
    }

    /** 已校验的动作与归一化后的参数；供接口层在审批门禁前做参数校验。 */
    public record ValidatedAction(OpsAction action, Map<String, String> params) {
    }

    private static final int MAX_BATCH_NODES = 200;

    private final OpsStore store;

    public OpsService(OpsStore store) {
        this.store = store;
    }

    public List<OpsAction> actions() {
        return OpsCatalog.actions();
    }

    /** 校验动作与参数，返回动作规格与归一化参数；未知动作或参数不合法抛 IllegalArgumentException。 */
    public ValidatedAction validateAction(String kind, Map<String, String> params) {
        OpsAction action = OpsCatalog.find(kind);
        if (action == null) {
            throw new IllegalArgumentException("未知动作: " + kind);
        }
        return new ValidatedAction(action, validate(action, params));
    }

    public OpsTask create(String node, String kind, Map<String, String> params,
                          String actor, String ip, String reason) {
        ValidatedAction checked = validateAction(kind, params);
        OpsAction action = checked.action();
        Map<String, String> normalized = checked.params();
        if (node == null || node.isBlank()) {
            throw new IllegalArgumentException("必须指定目标节点");
        }
        checkSupport(node, action);
        return store.create(node, kind, normalized, actor, ip, reason);
    }

    public BatchResult createBatch(List<String> nodes, String kind, Map<String, String> params,
                                   String actor, String ip, String reason) {
        ValidatedAction checked = validateAction(kind, params);
        OpsAction action = checked.action();
        Map<String, String> normalized = checked.params();
        List<String> targets = dedupe(nodes);
        if (targets.isEmpty()) {
            throw new IllegalArgumentException("必须指定至少一个目标节点");
        }
        if (targets.size() > MAX_BATCH_NODES) {
            throw new IllegalArgumentException("单次批量下发最多 " + MAX_BATCH_NODES +
                    " 个节点（当前 " + targets.size() + " 个）：请按分组分批下发");
        }
        String batchId = store.nextBatchId();
        List<BatchItem> items = new ArrayList<>(targets.size());
        int created = 0;
        for (String node : targets) {
            try {
                checkSupport(node, action);
                OpsTask t = store.create(node, kind, normalized, actor, ip, reason, batchId);
                items.add(new BatchItem(node, t.id, t.state, true, null));
                created++;
            } catch (UnsupportedActionException e) {
                items.add(new BatchItem(node, null, null, false, e.getMessage()));
            }
        }
        return new BatchResult(batchId, kind, targets.size(), created, targets.size() - created, items);
    }

    public CancelResult cancel(List<String> ids, String batchId, String actor) {
        List<OpsTask> targets = new ArrayList<>();
        if (batchId != null && !batchId.isBlank()) {
            targets.addAll(store.list(MAX_BATCH_NODES, null, null, null, batchId));
        } else {
            for (String id : ids == null ? List.<String>of() : ids) {
                if (id == null || id.isBlank()) continue;
                OpsTask t = store.get(id.trim());
                if (t != null) targets.add(t);
            }
        }
        List<CancelItem> items = new ArrayList<>();
        int cancelled = 0;
        int failed = 0;
        if (targets.isEmpty() && (ids == null || ids.isEmpty())) {
            return new CancelResult(0, 0, items);
        }
        for (OpsTask t : targets) {
            try {
                OpsTask done = store.cancel(t.id, actor);
                items.add(new CancelItem(t.id, t.node, true, done.state, null));
                cancelled++;
            } catch (RuntimeException e) {
                items.add(new CancelItem(t.id, t.node, false, t.state, e.getMessage()));
                failed++;
            }
        }
        return new CancelResult(cancelled, failed, items);
    }

    public void delete(String id) {
        OpsTask t = store.get(id);
        if (t == null) {
            throw new IllegalArgumentException("任务不存在");
        }
        if (!OpsState.terminal(t.state)) {
            throw new NotTerminalException("任务尚未结束，无法删除（请先取消或等待执行完成）");
        }
        store.delete(id);
    }

    public void checkSupport(String node, OpsAction action) {
        List<String> caps = store.caps(node);
        if (caps.isEmpty()) {
            throw new UnsupportedActionException("节点 " + node +
                    " 尚未声明支持下行操作（Agent 可能版本过低，或未在本机 agent.yaml 中启用 guards.ops）");
        }
        if (caps.contains(action.kind())) {
            return;
        }
        throw new UnsupportedActionException("节点 " + node + " 的 Agent 未声明支持动作「" +
                action.title() + "」（已声明：" + String.join(" / ", caps) + "）");
    }

    private static Map<String, String> validate(OpsAction action, Map<String, String> params) {
        Map<String, String> in = params == null ? Map.of() : params;
        for (String key : in.keySet()) {
            boolean known = action.params().stream().anyMatch(p -> p.name().equals(key));
            if (!known) {
                throw new IllegalArgumentException("动作 " + action.kind() + " 不支持参数 " + key);
            }
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (OpsAction.Param spec : action.params()) {
            String value = in.get(spec.name());
            value = value == null ? "" : value.trim();
            if (value.isEmpty()) {
                if (spec.required()) {
                    throw new IllegalArgumentException("动作 " + action.kind() + " 缺少必填参数 " + spec.name());
                }
                continue;
            }
            if (spec.pattern() != null && !spec.pattern().isBlank()
                    && !Pattern.compile(spec.pattern()).matcher(value).matches()) {
                throw new IllegalArgumentException("参数 " + spec.name() + " 取值不合法（示例：" + spec.example() + "）");
            }
            out.put(spec.name(), value);
        }
        return out;
    }

    private static List<String> dedupe(List<String> nodes) {
        Set<String> seen = new LinkedHashSet<>();
        for (String node : nodes == null ? List.<String>of() : nodes) {
            if (node == null) continue;
            String n = node.trim();
            if (!n.isEmpty()) seen.add(n);
        }
        return new ArrayList<>(seen);
    }

    public OpsTask take(String node, List<String> kinds) {
        return store.take(node, kinds);
    }

    public void applyResult(OpsStore.OpsResult result) {
        store.applyResult(result);
    }

    public void saveCaps(String node, List<String> kinds) {
        store.saveCaps(node, kinds);
    }

    public OpsStore store() {
        return store;
    }
}
