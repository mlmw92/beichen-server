package com.inspur.beichen.log;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class LogHit {
    public long ts;
    public String node;
    public String source;
    public String pattern;
    public String text;
    public Map<String, String> fields;
    public LogOriginView origin;

    public static class LogOriginView {
        public String namespace;
        public String pod;
        public String container;
    }

    public static class Result {
        public List<LogHit> lines = new ArrayList<>();
        public boolean truncated;
        public String cursor;
        public long scannedBytes;
        public long scannedLines;
        public int files;
    }

    public static class AppendResult {
        public int accepted;
        public int dropped;
        public String reason;
    }
}
