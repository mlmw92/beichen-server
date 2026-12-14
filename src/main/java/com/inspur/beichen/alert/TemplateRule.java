package com.inspur.beichen.alert;

import java.util.List;

/** 消息模板：渠道专属优先于通用模板，字段/标签/时间格式化由模板渲染器解释。 */
public class TemplateRule {

    public String name;
    public String channel;
    public List<String> severity;
    public List<String> ruleIds;
    public MatchSet when;
    public String template;

    public TemplateRule() {
    }

    public String getName() {
        return name;
    }

    public String getChannel() {
        return channel;
    }

    public List<String> getSeverity() {
        return severity;
    }

    public List<String> getRuleIds() {
        return ruleIds;
    }

    public MatchSet getWhen() {
        return when;
    }

    public String getTemplate() {
        return template;
    }
}
