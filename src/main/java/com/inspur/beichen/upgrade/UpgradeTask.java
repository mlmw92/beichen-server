package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * 已上传待应用（或已应用）的升级任务。
 *
 * <p>同时作为上传、应用与回退接口的响应模型；字段形状与前端升级页约定一致。</p>
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class UpgradeTask {

    /** 任务号：上传时为 &lt;nano&gt;-&lt;8hex&gt;，回退时为 rb-&lt;nano&gt;-&lt;8hex&gt;。 */
    public String id;
    /** 目标版本号。 */
    public String version;
    /** 升级说明（manifest.notes）。 */
    public String notes;
    /** 允许升级的最低当前版本（manifest.previous_version_min）。 */
    public String previousVersionMin;
    /** 上传时间（毫秒时间戳）。 */
    public long uploadedAt;
    /** 状态：pending | applying | success | failed（成功应用后为 success，与 Go 版 result 一致）。 */
    public String status;
    /** 包内组件清单（含服务端计算出的 sha256 摘要）。 */
    public List<UpgradeComponent> components = new ArrayList<>();
    /** 当前架构 server 组件的架构标识；包内没有当前架构 server 时为空。 */
    public String serverArch;
    /** 当前架构 server 文件字节数，仅用于前端展示。 */
    public long serverSize;
    /** web 目录总字节数，仅用于前端展示。 */
    public long webSize;
    /** 包内包含的 agent 架构列表，用于前端展示与 Agent 升级页判断 CDN 是否有对应架构。 */
    public List<String> agentArches = new ArrayList<>();
    /** 应用/回退失败原因，多个错误以分号连接。 */
    public String error;

    /** 深拷贝任务及其组件列表，避免调用方修改内部状态。 */
    public UpgradeTask copy() {
        UpgradeTask t = new UpgradeTask();
        t.id = id;
        t.version = version;
        t.notes = notes;
        t.previousVersionMin = previousVersionMin;
        t.uploadedAt = uploadedAt;
        t.status = status;
        if (components != null) {
            for (UpgradeComponent c : components) {
                t.components.add(c.copy());
            }
        }
        t.serverArch = serverArch;
        t.serverSize = serverSize;
        t.webSize = webSize;
        if (agentArches != null) {
            t.agentArches = new ArrayList<>(agentArches);
        }
        t.error = error;
        return t;
    }
}
