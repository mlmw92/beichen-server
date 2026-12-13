package com.inspur.beichen.log;

import java.util.ArrayList;
import java.util.List;

public class LogQuery {
    public long from;
    public long to;
    public String keyword;
    public String regex;
    public List<String> nodes = new ArrayList<>();
    public List<String> sources = new ArrayList<>();
    public int limit = 200;
    public java.util.Map<String, String> fields = new java.util.LinkedHashMap<>();
    public List<PodFilter> pods = new ArrayList<>();

    public record PodFilter(String namespace, String pod) {
    }
}
