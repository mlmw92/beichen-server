package com.inspur.beichen.screen;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 数据大屏模块显隐配置，字段与 Go 版 {@code config.ScreenConfig} 一一对应，
 * 以明文 YAML 持久化到配置文档命名空间 {@code screen}。
 */
public class ScreenConfig {

    /** 模块开关表：kpiTop/hostMonitor/middlewareMonitor/nginxAnalysis/alerts。 */
    public Map<String, Boolean> modules = new LinkedHashMap<>();
    /** 大屏数据自动刷新间隔（秒），可选 10/20/30/60。 */
    public int refreshInterval = 30;
    /** 服务器（数据中心）所在省级行政区；空表示由 server 自动探测。 */
    public String deployLocation = "";

    /** 返回默认全开的大屏配置（刷新间隔 30 秒、所在地自动探测）。 */
    public static ScreenConfig defaultConfig() {
        ScreenConfig c = new ScreenConfig();
        c.modules = new LinkedHashMap<>();
        c.modules.put("kpiTop", true);
        c.modules.put("hostMonitor", true);
        c.modules.put("middlewareMonitor", true);
        c.modules.put("nginxAnalysis", true);
        c.modules.put("alerts", true);
        c.refreshInterval = 30;
        c.deployLocation = "";
        return c;
    }

    /** 深拷贝配置，避免调用方修改内存中的共享实例。 */
    public ScreenConfig copy() {
        ScreenConfig c = new ScreenConfig();
        c.modules = modules == null ? new LinkedHashMap<>() : new LinkedHashMap<>(modules);
        c.refreshInterval = refreshInterval;
        c.deployLocation = deployLocation == null ? "" : deployLocation;
        return c;
    }
}
