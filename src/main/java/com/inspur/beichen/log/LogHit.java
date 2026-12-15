package com.inspur.beichen.log;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 单条日志检索命中结果。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class LogHit {
    /** 日志时间（毫秒时间戳）。 */
    public long ts;
    /** 节点主机名。 */
    public String node;
    /** 日志来源。 */
    public String source;
    /** 命中模式名。 */
    public String pattern;
    /** 日志正文。 */
    public String text;
    /** 从正文提取的结构化字段。 */
    public Map<String, String> fields;
    /** 容器来源身份。 */
    public LogOriginView origin;

    /** 检索结果中的容器来源视图。 */
    public static class LogOriginView {
        /** 命名空间。 */
        public String namespace;
        /** Pod 名。 */
        public String pod;
        /** 容器名。 */
        public String container;
    }

    /** 日志检索结果分页信息。 */
    public static class Result {
        /** 当前页命中日志。 */
        public List<LogHit> lines = new ArrayList<>();
        /** 是否还有更多结果被截断。 */
        public boolean truncated;
        /** 下一页游标。 */
        public String cursor;
        /** 扫描字节数（本地后端才有）。 */
        public long scannedBytes;
        /** 扫描行数（本地后端才有）。 */
        public long scannedLines;
        /** 涉及文件数（本地后端才有）。 */
        public int files;
    }

    /** 日志写入回执。 */
    public static class AppendResult {
        /** 接收行数。 */
        public int accepted;
        /** 丢弃行数。 */
        public int dropped;
        /** 丢弃原因。 */
        public String reason;
    }
}
