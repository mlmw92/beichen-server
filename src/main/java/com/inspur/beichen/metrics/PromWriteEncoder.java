package com.inspur.beichen.metrics;

import com.inspur.beichen.ingest.Metric;
import org.iq80.snappy.Snappy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Prometheus Remote Write 编码器：按标签分组样本，手写 protobuf 后 Snappy 压缩。 */
public final class PromWriteEncoder {

    /**
     * 把指标列表编码为 Remote Write 请求体。
     * 相同标签集合的样本合并到同一 TimeSeries；标签按键排序保证输出稳定。
     */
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

    /**
     * 单个样本。
     *
     * @param timestamp 毫秒时间戳
     * @param value     样本值
     */
    private record Sample(long timestamp, double value) {
    }

    /** 一组标签及其全部样本，可编码为 protobuf TimeSeries 消息。 */
    private static final class TimeSeries {
        /** 标签集合（已按键排序）。 */
        final Map<String, String> labels;
        /** 样本列表。 */
        final List<Sample> samples = new ArrayList<>();

        /** 指定标签集合。 */
        TimeSeries(Map<String, String> labels) {
            this.labels = labels;
        }

        /** 编码为 protobuf TimeSeries：field 1 为 Label，field 2 为 Sample。 */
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

    /** 写入 varint 类型字段（wire type 0）。 */
    private static void writeVarintField(ByteArrayOutputStream out, int field, long value) {
        writeVarint(out, (field << 3));
        writeVarint(out, value);
    }

    /** 写入 fixed64 类型字段（wire type 1，小端 8 字节）。 */
    private static void writeFixed64(ByteArrayOutputStream out, int field, long bits) {
        writeVarint(out, (field << 3) | 1);
        for (int i = 0; i < 8; i++) {
            out.write((int) (bits >>> (8 * i)) & 0xff);
        }
    }

    /** 写入长度分隔的字节字段（wire type 2）。 */
    private static void writeBytes(ByteArrayOutputStream out, int field, byte[] bytes) {
        writeVarint(out, (field << 3) | 2);
        writeVarint(out, bytes.length);
        out.writeBytes(bytes);
    }

    /** 写入无符号 varint（LEB128）。 */
    private static void writeVarint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7fL) != 0) {
            out.write((int) (value & 0x7f) | 0x80);
            value >>>= 7;
        }
        out.write((int) value);
    }
}
