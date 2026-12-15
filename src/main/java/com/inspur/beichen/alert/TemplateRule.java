package com.inspur.beichen.alert;

import java.util.List;

/** 消息模板：渠道专属优先于通用模板，字段/标签/时间格式化由模板渲染器解释。 */
public class TemplateRule {

    /** 模板名称。 */
    public String name;
    /** 适用渠道（空表示通用）。 */
    public String channel;
    /** 适用告警级别列表。 */
    public List<String> severity;
    /** 适用规则 ID 列表。 */
    public List<String> ruleIds;
    /** 匹配条件。 */
    public MatchSet when;
    /** 模板正文。 */
    public String template;

    /** 创建默认 TemplateRule 实例。 */
    public TemplateRule() {
    }

    /** 返回模板名称。 */
    public String getName() {
        return name;
    }

    /** 返回适用渠道。 */
    public String getChannel() {
        return channel;
    }

    /** 返回适用级别列表。 */
    public List<String> getSeverity() {
        return severity;
    }

    /** 返回适用规则 ID 列表。 */
    public List<String> getRuleIds() {
        return ruleIds;
    }

    /** 返回匹配条件。 */
    public MatchSet getWhen() {
        return when;
    }

    /** 返回模板正文。 */
    public String getTemplate() {
        return template;
    }
}
