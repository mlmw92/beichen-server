package com.inspur.beichen.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.inspur.beichen.auth.RequirePermission;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 系统 UI 品牌与模块开关接口：GET 允许匿名读取，PUT 部分更新需 system:config。 */
@RestController
public class UiSettingsController {

    /** UI 配置存储。 */
    private final UiSettingsStore store;

    /** 注入 UI 配置存储。 */
    public UiSettingsController(UiSettingsStore store) {
        this.store = store;
    }

    /** 返回当前品牌与模块开关配置（登录页与未登录场景也需要展示系统名称与 Logo）。 */
    @GetMapping("/api/v1/ui/settings")
    public UiConfig get() {
        return store.get();
    }

    /**
     * 部分更新配置：请求体未出现或为 null 的字段保持原值，
     * 避免「只保存模块开关」把名称/Logo/副标题一起清空。
     */
    @PutMapping("/api/v1/ui/settings")
    @RequirePermission("system:config")
    public Map<String, Object> save(@RequestBody(required = false) JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("请求格式错误");
        }
        UiConfig cfg = store.get();
        if (present(body, "name")) {
            cfg.name = text(body.get("name"));
        }
        if (present(body, "logo")) {
            cfg.logo = text(body.get("logo"));
        }
        if (present(body, "footer")) {
            cfg.footer = text(body.get("footer"));
        }
        if (present(body, "subtitle")) {
            cfg.subtitle = text(body.get("subtitle"));
        }
        if (present(body, "disabled")) {
            JsonNode node = body.get("disabled");
            if (!node.isArray()) {
                throw new IllegalArgumentException("请求格式错误");
            }
            List<String> list = new ArrayList<>();
            for (JsonNode item : node) {
                if (!item.isTextual()) {
                    throw new IllegalArgumentException("请求格式错误");
                }
                list.add(item.asText());
            }
            cfg.disabled = list;
        }
        UiConfig saved = store.save(cfg);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("config", saved);
        return resp;
    }

    /** 字段出现且不是 JSON null（对齐 Go 指针字段：null 视为未提供）。 */
    private static boolean present(JsonNode body, String field) {
        return body.has(field) && !body.get(field).isNull();
    }

    /** 读取必须为字符串的字段，类型不符返回 400。 */
    private static String text(JsonNode node) {
        if (!node.isTextual()) {
            throw new IllegalArgumentException("请求格式错误");
        }
        return node.asText();
    }
}
