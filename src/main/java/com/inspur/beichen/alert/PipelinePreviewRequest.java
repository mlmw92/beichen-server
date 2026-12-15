package com.inspur.beichen.alert;

/** 管道试算请求：可携带待保存配置与自定义事件，均不修改线上配置。 */
public class PipelinePreviewRequest {

    /** 待试算的管道配置。 */
    public PipelineConfig config;
    /** 试算渠道。 */
    public String channel;
    /** 自定义事件。 */
    public AlertEvent event;

    /** 返回管道配置。 */
    public PipelineConfig getConfig() {
        return config;
    }

    /** 返回试算渠道。 */
    public String getChannel() {
        return channel;
    }

    /** 返回自定义事件。 */
    public AlertEvent getEvent() {
        return event;
    }
}
