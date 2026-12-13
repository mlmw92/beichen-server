package com.inspur.beichen.metrics;

import java.util.List;
import java.util.Map;

public record Series(Map<String, String> labels, List<Point> points) {
}
