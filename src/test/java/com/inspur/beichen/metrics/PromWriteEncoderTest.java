package com.inspur.beichen.metrics;

import com.google.protobuf.CodedInputStream;
import com.inspur.beichen.ingest.Metric;
import org.iq80.snappy.Snappy;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class PromWriteEncoderTest {

    @Test
    void encodesSortedLabelsAndNodeIsAuthoritative() throws Exception {
        Metric m = new Metric();
        m.node = "h1";
        m.name = "cpu_usage";
        m.labels = new HashMap<>(Map.of("node", "evil", "group", "prod"));
        m.value = 1.5;
        m.timestamp = 123L;

        byte[] compressed = new PromWriteEncoder().encode(List.of(m));
        byte[] raw = Snappy.uncompress(compressed, 0, compressed.length);
        CodedInputStream in = CodedInputStream.newInstance(raw);
        assertEquals(1, in.readTag() >>> 3);
        int tsLen = in.readRawVarint32();
        int tsEnd = in.getTotalBytesRead() + tsLen;
        Map<String, String> labels = new HashMap<>();
        List<String> labelOrder = new ArrayList<>();
        double value = 0;
        long ts = 0;
        while (in.getTotalBytesRead() < tsEnd) {
            int tag = in.readTag();
            if (tag >>> 3 == 1) {
                int len = in.readRawVarint32();
                int end = in.getTotalBytesRead() + len;
                String name = null, val = null;
                while (in.getTotalBytesRead() < end) {
                    int t = in.readTag();
                    if (t >>> 3 == 1) name = in.readStringRequireUtf8();
                    else if (t >>> 3 == 2) val = in.readStringRequireUtf8();
                    else in.skipField(t);
                }
                labels.put(name, val);
                labelOrder.add(name);
            } else if (tag >>> 3 == 2) {
                int len = in.readRawVarint32();
                int end = in.getTotalBytesRead() + len;
                while (in.getTotalBytesRead() < end) {
                    int t = in.readTag();
                    if (t >>> 3 == 1) value = in.readDouble();
                    else if (t >>> 3 == 2) ts = in.readInt64();
                    else in.skipField(t);
                }
            } else {
                in.skipField(tag);
            }
        }
        assertEquals("h1", labels.get("node"));
        assertEquals("prod", labels.get("group"));
        assertEquals(List.of("__name__", "group", "node"), labelOrder);
        assertEquals(1.5, value);
        assertEquals(123L, ts);
    }

    @Test
    void encodesNullNameAndLabelValueAsEmpty() throws Exception {
        Metric m = new Metric();
        m.node = "h1";
        m.name = null;
        Map<String, String> labels = new HashMap<>();
        labels.put("env", null);
        m.labels = labels;
        m.value = 1;
        m.timestamp = 1;

        byte[] compressed = new PromWriteEncoder().encode(List.of(m));
        byte[] raw = Snappy.uncompress(compressed, 0, compressed.length);
        CodedInputStream in = CodedInputStream.newInstance(raw);
        assertEquals(1, in.readTag() >>> 3);
        int tsLen = in.readRawVarint32();
        int tsEnd = in.getTotalBytesRead() + tsLen;
        Map<String, String> decoded = new HashMap<>();
        while (in.getTotalBytesRead() < tsEnd) {
            int tag = in.readTag();
            if (tag >>> 3 != 1) {
                in.skipField(tag);
                continue;
            }
            int len = in.readRawVarint32();
            int end = in.getTotalBytesRead() + len;
            String name = null, val = null;
            while (in.getTotalBytesRead() < end) {
                int t = in.readTag();
                if (t >>> 3 == 1) name = in.readStringRequireUtf8();
                else if (t >>> 3 == 2) val = in.readStringRequireUtf8();
                else in.skipField(t);
            }
            decoded.put(name, val);
        }

        assertEquals("", decoded.get("__name__"));
        assertEquals("", decoded.get("env"));
    }
}
