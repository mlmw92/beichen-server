package com.inspur.beichen.log;

import java.util.ArrayList;
import java.util.List;

/** 日志检索条件。 */
public class LogQuery {
    /** 起始时间（毫秒时间戳，含）。 */
    public long from;
    /** 结束时间（毫秒时间戳，含）。 */
    public long to;
    /** 全文关键词。 */
    public String keyword;
    /** 正则表达式（与 keyword 二选一，优先正则）。 */
    public String regex;
    /** 节点过滤。 */
    public List<String> nodes = new ArrayList<>();
    /** 来源过滤。 */
    public List<String> sources = new ArrayList<>();
    /** 返回条数上限。 */
    public int limit = 200;
    /** 结构化字段精确过滤（key=value）。 */
    public java.util.Map<String, String> fields = new java.util.LinkedHashMap<>();
    /** 容器身份过滤（命名空间 + Pod）。 */
    public List<PodFilter> pods = new ArrayList<>();

    /** 容器过滤条件。 */
    public record PodFilter(String namespace, String pod) {
    }
}
