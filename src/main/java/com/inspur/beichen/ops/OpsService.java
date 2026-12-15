package com.inspur.beichen.ops;

import org.springframework.beans.factory.annotation.Autowired;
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
    private OpsFileStore files;

    public OpsService(OpsStore store) {
        this.store = store;
    }

    /** 注入文件分发内容存储，并同步给任务存储（领取 file.push 时需要注入内容）。 */
    @Autowired(required = false)
    public void setFileStore(OpsFileStore files) {
        this.files = files;
        this.store.setFileStore(files);
    }

    public boolean filesEnabled() {
        return files != null;
    }

    /** 保存一个待分发的文件，返回引用记录；淘汰保护交给任务存储判断引用是否仍被占用。 */
    public OpsFileRecord saveFile(String name, byte[] content, String by) {
        if (files == null) {
            throw new IllegalStateException("服务端未启用操作文件存储");
        }
        return files.save(name, content, by, store::fileRefInUse);
    }

    public List<OpsFileRecord> listFiles() {
        return files == null ? List.of() : files.list();
    }

    /**
     * 取动作对应的上传文件元信息。
     *
     * <p>文件分发要求 fileId 指向一份确实存在的内容：等下发时才发现找不到，用户看到的是
     * “任务建好了但一直失败”。非文件分发动作返回 null。</p>
     */
    public OpsFileRecord resolveFile(OpsAction action, Map<String, String> params) {
        if (action == null || !OpsCatalog.FILE_PUSH.equals(action.kind())) {
            return null;
        }
        String ref = params == null ? null : params.get("fileId");
        if (files == null) {
            throw new IllegalArgumentException("服务端未启用操作文件存储，无法创建文件分发任务");
        }
        OpsFileRecord rec = files.get(ref);
        if (rec == null) {
            throw new IllegalArgumentException("文件引用 " + ref + " 不存在或内容已被清理，请重新上传后再下发");
        }
        return rec;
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
        // 输入合法性（400 一类）先于能力协商（409 一类）判：引用号写错要立刻说。
        OpsFileRecord fileRec = resolveFile(action, normalized);
        if (node == null || node.isBlank()) {
            throw new IllegalArgumentException("必须指定目标节点");
        }
        checkSupport(node, action);
        return store.create(node, kind, normalized, actor, ip, reason, "", fileRec);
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
        // 文件分发：内容只需解析一次，整批共用同一份快照（内容不在任务里，只在领取时注入）。
        OpsFileRecord fileRec = resolveFile(action, normalized);
        String batchId = store.nextBatchId();
        List<BatchItem> items = new ArrayList<>(targets.size());
        int created = 0;
        for (String node : targets) {
            try {
                checkSupport(node, action);
                OpsTask t = store.create(node, kind, normalized, actor, ip, reason, batchId, fileRec);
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
        if (!action.readOnly()) {
            // 提示必须指向这台机器真正要改的那一项。
            if (OpsCatalog.FILE_PUSH.equals(action.kind())) {
                throw new UnsupportedActionException("节点 " + node +
                        " 未放行文件分发——需在该节点 agent.yaml 的 guards.ops.file 中把 write 设为 true，" +
                        "并把允许写入的目录加入 dirs 清单（默认不放行；它与「重启服务」是两个独立的同意）");
            }
            throw new UnsupportedActionException("节点 " + node + " 未放行写操作「" + action.title() +
                    "」——需在该节点 agent.yaml 的 guards.ops 中把 write 设为 true，" +
                    "并把单元加入 units 清单（默认只读，写操作必须由机器自己同意）");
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
