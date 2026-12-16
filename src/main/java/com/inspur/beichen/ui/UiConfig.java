package com.inspur.beichen.ui;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * 系统 UI 品牌与模块开关配置，字段与 Go 版 {@code uicfg.UIConfig} 一一对应，
 * 以明文 YAML 持久化到配置文档命名空间 {@code ui}，两版可互相读写。
 */
public class UiConfig {

    /** 系统名称。 */
    public String name = "北辰";
    /** 可选 Logo：图片 data URL（data:image/...;base64,）或 http(s) 链接。 */
    public String logo = "";
    /** 页脚文本（支持 HTML），空则隐藏。 */
    public String footer = "";
    /** 侧栏副标题（如「运维平台」），留空则不显示。 */
    public String subtitle = "运维平台";
    /**
     * 已关闭的模块或页面 key（见前端 modules/catalog.js）。
     * 用关闭清单而不是开启清单：全量开启时不需要任何配置，升级新增的页面会自动出现。
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> disabled = new ArrayList<>();

    /** 深拷贝配置，避免调用方修改内存中的共享实例。 */
    public UiConfig copy() {
        UiConfig c = new UiConfig();
        c.name = name;
        c.logo = logo;
        c.footer = footer;
        c.subtitle = subtitle;
        c.disabled = disabled == null ? new ArrayList<>() : new ArrayList<>(disabled);
        return c;
    }
}
