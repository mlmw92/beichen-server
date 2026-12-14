package com.inspur.beichen.alert;

import java.util.ArrayList;
import java.util.List;

/** 告警事件管道配置：relabel 重写标签、enrich 注入标签、templates 按渠道渲染正文。 */
public class PipelineConfig {

    public List<RelabelRule> relabels = new ArrayList<>();
    public List<EnrichRule> enrich = new ArrayList<>();
    public List<TemplateRule> templates = new ArrayList<>();

    public PipelineConfig() {
    }

    public PipelineConfig(List<RelabelRule> relabels, List<EnrichRule> enrich,
                          List<TemplateRule> templates) {
        this.relabels = relabels == null ? new ArrayList<>() : new ArrayList<>(relabels);
        this.enrich = enrich == null ? new ArrayList<>() : new ArrayList<>(enrich);
        this.templates = templates == null ? new ArrayList<>() : new ArrayList<>(templates);
    }

    public List<RelabelRule> getRelabels() {
        return relabels;
    }

    public List<EnrichRule> getEnrich() {
        return enrich;
    }

    public List<TemplateRule> getTemplates() {
        return templates;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof PipelineConfig c)) {
            return false;
        }
        return java.util.Objects.equals(relabels, c.relabels)
                && java.util.Objects.equals(enrich, c.enrich)
                && java.util.Objects.equals(templates, c.templates);
    }

    @Override
    public int hashCode() {
        return java.util.Objects.hash(relabels, enrich, templates);
    }
}
