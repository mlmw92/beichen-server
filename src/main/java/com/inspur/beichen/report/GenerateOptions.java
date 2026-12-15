package com.inspur.beichen.report;

import com.inspur.beichen.inspect.ScopeSnapshot;

import java.util.List;
import java.util.Map;

/** 一次报告生成的选项。 */
public class GenerateOptions {
    /** 报告类型。 */
    public String type;
    /** 要生成的章节；空 = 全选（默认全开）。 */
    public List<String> sections;
    /** 资源范围（节点维度 + 业务标签维度）。 */
    public ScopeSnapshot scope;
    /** 生成者无权限的章节（ID → 原因）。 */
    public Map<String, String> skipped;
    /** 触发者（手动为登录名，定时为 schedule）。 */
    public String actor;

    /** 无参构造，供反序列化与测试使用。 */
    public GenerateOptions() {
    }

    /**
     * 构造报告生成选项。
     *
     * @param type     报告类型
     * @param sections 要生成的章节 ID 列表
     * @param scope    资源范围
     * @param skipped  无权限跳过的章节及原因
     * @param actor    触发者
     */
    public GenerateOptions(String type, List<String> sections, ScopeSnapshot scope,
                           Map<String, String> skipped, String actor) {
        this.type = type;
        this.sections = sections;
        this.scope = scope;
        this.skipped = skipped;
        this.actor = actor;
    }

    /** 判断指定章节是否被选中；sections 为空表示全选。 */
    public boolean selected(String id) {
        if (sections == null || sections.isEmpty()) {
            return true;
        }
        return sections.contains(id);
    }
}
