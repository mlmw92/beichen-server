package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 升级包内一个组件：server / agent / web / agent-script。
 *
 * <p>字段直接对应 manifest.json 中的 components 元素；上传成功后 {@link #checksum}
 * 会被服务端按包内实际文件重新计算并回填，应用前再次校验。</p>
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@JsonIgnoreProperties(ignoreUnknown = true)
public class UpgradeComponent {

    /** 组件名：server / web / agent / agent-script，决定应用时的目标位置。 */
    public String name;
    /** 目标架构（amd64 / arm64 / arm 等）；server 与 agent 组件使用。 */
    public String arch;
    /** 包内相对路径（相对解压根目录），例如 agent、web、install.sh。 */
    public String source;
    /** manifest 中声明的目标路径，仅透传展示；实际目标由服务端配置决定。 */
    public String target;
    /** 动作类型：replace 表示单文件替换，sync_dir 表示 web 目录同步。 */
    public String action;
    /** 目标文件权限（八进制字符串，如 "0755"）；为空时按组件类型取默认值。 */
    public String mode;
    /** 文件内容摘要，格式为 "sha256:<64 位十六进制>"；目录组件为空。 */
    public String checksum;
    /** 组件自身版本（可选）；agent 组件填写时作为 CDN 最新 Agent 版本，缺省回退到升级包版本。 */
    public String version;

    /** 深拷贝，避免接口返回或并发修改时共享可变字段。 */
    public UpgradeComponent copy() {
        UpgradeComponent c = new UpgradeComponent();
        c.name = name;
        c.arch = arch;
        c.source = source;
        c.target = target;
        c.action = action;
        c.mode = mode;
        c.checksum = checksum;
        c.version = version;
        return c;
    }
}
