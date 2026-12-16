package com.inspur.beichen.dashboard;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 自定义仪表盘实体：一块看板由名称、更新时间与若干指标面板组成。
 * 字段名与 Go 版 JSON/YAML 一致（camelCase），支持两版互读。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class Dashboard {

    /** 看板 ID（形如 db-<nanos>）。 */
    public String id;
    /** 看板名称。 */
    public String name;
    /** 最后更新时间（毫秒时间戳）。 */
    public long updated;
    /** 面板列表（始终非 null）。 */
    public List<Panel> panels = new ArrayList<>();

    /**
     * 仪表盘面板：绑定一个指标与图表类型，可限定主机/实例/标签与时间范围。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Panel {
        /** 面板标题。 */
        public String title;
        /** 图表类型：line / area / bar / gauge。 */
        public String chartType;
        /** 指标名（来自指标目录）。 */
        public String metric;
        /** 限定主机（空=全部）。 */
        public String node;
        /** 限定中间件实例标识（可选）。 */
        public String instance;
        /** 附加筛选标签（如 disk/iface）。 */
        public Map<String, String> labels;
        /** 时间范围，如 1h/6h/24h/7d。 */
        public String range;
        /** 步长（毫秒），空表示按默认降采样。 */
        public Long step;
        /** 宽度档位：half/full（空=half）。 */
        public String size;
    }
}
