package com.inspur.beichen.report;

import java.util.List;

/** 日志后端自述能力与存储现状（报告只转述，不含日志正文）。 */
public interface ReportLogs {

    /**
     * 日志扫描预算。
     *
     * @param bytes 字节上限
     * @param lines 行数上限
     */
    record ScanBudget(long bytes, int lines) {
    }

    /**
     * 日志存储统计。
     *
     * @param sources    日志来源数
     * @param nodes      覆盖节点数
     * @param oldestDay  最早日期
     * @param newestDay  最新日期
     * @param bytes      总字节数
     * @param truncated  是否被截断
     * @param probeError 探测错误
     */
    record StorageStats(int sources, int nodes, String oldestDay, String newestDay,
                        long bytes, boolean truncated, String probeError) {
    }

    /**
     * 日志后端能力描述。
     *
     * @param backend       后端名称
     * @param fullTextIndex 是否支持全文索引
     * @param fieldIndex    是否支持字段索引
     * @param notes         提示说明
     * @param scanBudget    扫描预算（可为 null）
     * @param storage       存储统计
     */
    record LogCapability(String backend, boolean fullTextIndex, boolean fieldIndex,
                         List<String> notes, ScanBudget scanBudget, StorageStats storage) {
    }

    /** 查询日志后端能力与存储现状。 */
    LogCapability capability();
}
