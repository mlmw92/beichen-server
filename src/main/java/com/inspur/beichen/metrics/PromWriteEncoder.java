package com.inspur.beichen.metrics;

import com.inspur.beichen.ingest.Metric;
import org.iq80.snappy.Snappy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class PromWriteEncoder {

    public byte[] encode(List<Metric> metrics) {
        if (metrics == null || metrics.isEmpty()) {
            return new byte[0];
        }
        Map<String, TimeSeries> groups = new LinkedHashMap<>();
        for (Metric m : metrics) {
            if (m == null) continue;
            Map<String, String> labels = new TreeMap<>();
            labels.put("__name__", m.name == null ? "" : m.name);
            labels.put("node", m.node == null ? "" : m.node);
            if (m.labels != null) {
                for (Map.Entry<String, String> e : m.labels.entrySet()) {
                    if (!"node".equals(e.getKey())) {
                        labels.put(e.getKey(), e.getValue() == null ? "" : e.getValue());
                    }
                }
            }
            String key = labels.toString();
            groups.computeIfAbsent(key, k -> new TimeSeries(labels))
                    .samples.add(new Sample(m.timestamp, m.value));
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (TimeSeries ts : groups.values()) {
            writeBytes(body, 1, ts.encode());
        }
        return Snappy.compress(body.toByteArray());
    }

    private record Sample(long timestamp, double value) {
    }

    private static final class TimeSeries {
        final Map<String, String> labels;
        final List<Sample> samples = new ArrayList<>();

        TimeSeries(Map<String, String> labels) {
            this.labels = labels;
        }

        byte[] encode() {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (Map.Entry<String, String> e : labels.entrySet()) {
                ByteArrayOutputStream label = new ByteArrayOutputStream();
                writeBytes(label, 1, e.getKey().getBytes(StandardCharsets.UTF_8));
                writeBytes(label, 2, e.getValue().getBytes(StandardCharsets.UTF_8));
                writeBytes(out, 1, label.toByteArray());
            }
            for (Sample s : samples) {
                ByteArrayOutputStream sample = new ByteArrayOutputStream();
                writeFixed64(sample, 1, Double.doubleToRawLongBits(s.value()));
                writeVarintField(sample, 2, s.timestamp());
                writeBytes(out, 2, sample.toByteArray());
            }
            return out.toByteArray();
        }
    }

    private static void writeVarintField(ByteArrayOutputStream out, int field, long value) {
        writeVarint(out, (field << 3));
        writeVarint(out, value);
    }

    private static void writeFixed64(ByteArrayOutputStream out, int field, long bits) {
        writeVarint(out, (field << 3) | 1);
        for (int i = 0; i < 8; i++) {
            out.write((int) (bits >>> (8 * i)) & 0xff);
        }
    }

    private static void writeBytes(ByteArrayOutputStream out, int field, byte[] bytes) {
        writeVarint(out, (field << 3) | 2);
        writeVarint(out, bytes.length);
        out.writeBytes(bytes);
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7fL) != 0) {
            out.write((int) (value & 0x7f) | 0x80);
            value >>>= 7;
        }
        out.write((int) value);
    }
}
