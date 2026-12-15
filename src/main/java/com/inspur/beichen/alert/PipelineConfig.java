package com.inspur.beichen.alert;

import java.util.ArrayList;
import java.util.List;

/** 告警事件管道配置：relabel 重写标签、enrich 注入标签、templates 按渠道渲染正文。 */
public class PipelineConfig {

    /** 标签重写规则。 */
    public List<RelabelRule> relabels = new ArrayList<>();
    /** 标签注入规则。 */
    public List<EnrichRule> enrich = new ArrayList<>();
    /** 消息模板规则。 */
    public List<TemplateRule> templates = new ArrayList<>();

    /** 创建默认 PipelineConfig 实例。 */
    public PipelineConfig() {
    }

    /** 以给定规则列表构造配置（null 转空列表，做浅拷贝）。 */
    public PipelineConfig(List<RelabelRule> relabels, List<EnrichRule> enrich,
                          List<TemplateRule> templates) {
        this.relabels = relabels == null ? new ArrayList<>() : new ArrayList<>(relabels);
        this.enrich = enrich == null ? new ArrayList<>() : new ArrayList<>(enrich);
        this.templates = templates == null ? new ArrayList<>() : new ArrayList<>(templates);
    }

    /** 返回标签重写规则。 */
    public List<RelabelRule> getRelabels() {
        return relabels;
    }

    /** 返回标签注入规则。 */
    public List<EnrichRule> getEnrich() {
        return enrich;
    }

    /** 返回消息模板规则。 */
    public List<TemplateRule> getTemplates() {
        return templates;
    }

    /** 按三组规则内容比较相等。 */
    @Override
    public boolean equals(Object other) {
        if (!(other instanceof PipelineConfig c)) {
            return false;
        }
        return java.util.Objects.equals(relabels, c.relabels)
                && java.util.Objects.equals(enrich, c.enrich)
                && java.util.Objects.equals(templates, c.templates);
    }

    /** 按三组规则计算哈希。 */
    @Override
    public int hashCode() {
        return java.util.Objects.hash(relabels, enrich, templates);
    }
}
