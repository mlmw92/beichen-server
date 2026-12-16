package com.inspur.beichen.screen;

import com.inspur.beichen.auth.RequirePermission;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 数据大屏配置接口：读取与保存模块显隐、刷新间隔与部署地，均需 system:config 权限。 */
@RestController
public class ScreenConfigController {

    /** 大屏配置存储。 */
    private final ScreenConfigStore store;

    /** 注入大屏配置存储。 */
    public ScreenConfigController(ScreenConfigStore store) {
        this.store = store;
    }

    /** 返回当前数据大屏配置。 */
    @GetMapping("/api/v1/screen/config")
    @RequirePermission("system:config")
    public ScreenConfig get() {
        return store.get();
    }

    /**
     * 保存大屏配置：刷新间隔 0 视为未传并沿用默认 30 秒，
     * 其余值必须为 10/20/30/60；部署地留空表示自动探测，非空须为省级行政区。
     */
    @PutMapping("/api/v1/screen/config")
    @RequirePermission("system:config")
    public Map<String, Object> save(@RequestBody(required = false) ScreenConfig incoming) {
        if (incoming == null) {
            throw new IllegalArgumentException("请求体解析失败");
        }
        if (incoming.refreshInterval != 0 && !ScreenConfigStore.isValidRefreshInterval(incoming.refreshInterval)) {
            throw new IllegalArgumentException("刷新间隔仅支持 10/20/30/60 秒");
        }
        if (incoming.deployLocation != null && !incoming.deployLocation.isEmpty()
                && !ScreenConfigStore.isValidDeployLocation(incoming.deployLocation)) {
            throw new IllegalArgumentException("服务器所在地需为省级行政区名称");
        }
        if (incoming.refreshInterval == 0) {
            incoming.refreshInterval = ScreenConfig.defaultConfig().refreshInterval;
        }
        store.save(incoming);
        return Map.of("message", "已保存");
    }
}
