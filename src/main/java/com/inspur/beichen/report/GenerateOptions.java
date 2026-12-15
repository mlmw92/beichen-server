package com.inspur.beichen.report;

import com.inspur.beichen.inspect.ScopeSnapshot;

import java.util.List;
import java.util.Map;

/** 一次报告生成的选项。 */
public class GenerateOptions {
    public String type;
    /** 要生成的章节；空 = 全选（默认全开）。 */
    public List<String> sections;
    /** 资源范围（节点维度 + 业务标签维度）。 */
    public ScopeSnapshot scope;
    /** 生成者无权限的章节（ID → 原因）。 */
    public Map<String, String> skipped;
    /** 触发者（手动为登录名，定时为 schedule）。 */
    public String actor;

    public GenerateOptions() {
    }

    public GenerateOptions(String type, List<String> sections, ScopeSnapshot scope,
                           Map<String, String> skipped, String actor) {
        this.type = type;
        this.sections = sections;
        this.scope = scope;
        this.skipped = skipped;
        this.actor = actor;
    }

    public boolean selected(String id) {
        if (sections == null || sections.isEmpty()) {
            return true;
        }
        return sections.contains(id);
    }
}
