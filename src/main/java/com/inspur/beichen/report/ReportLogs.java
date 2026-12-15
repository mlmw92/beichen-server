package com.inspur.beichen.report;

import java.util.List;

/** 日志后端自述能力与存储现状（报告只转述，不含日志正文）。 */
public interface ReportLogs {

    record ScanBudget(long bytes, int lines) {
    }

    record StorageStats(int sources, int nodes, String oldestDay, String newestDay,
                        long bytes, boolean truncated, String probeError) {
    }

    record LogCapability(String backend, boolean fullTextIndex, boolean fieldIndex,
                         List<String> notes, ScanBudget scanBudget, StorageStats storage) {
    }

    LogCapability capability();
}
