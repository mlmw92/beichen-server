package com.inspur.beichen.alert;

/** 管道试算请求：可携带待保存配置与自定义事件，均不修改线上配置。 */
public class PipelinePreviewRequest {

    public PipelineConfig config;
    public String channel;
    public AlertEvent event;

    public PipelineConfig getConfig() {
        return config;
    }

    public String getChannel() {
        return channel;
    }

    public AlertEvent getEvent() {
        return event;
    }
}
