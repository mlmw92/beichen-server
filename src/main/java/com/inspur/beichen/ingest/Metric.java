package com.inspur.beichen.ingest;

import java.util.Map;

public class Metric {
    public String node;
    public String name;
    public Map<String, String> labels;
    public double value;
    public long timestamp;
}
