package com.inspur.beichen.ops;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.configdoc.ConfigDocumentPersister;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * 文件分发的内容存储：任务里只有引用（fileId），内容单独保管，领取时才注入下发副本。
 *
 * <p>与 Go 版落盘不同，北辰沿用统一的配置文档持久化：索引存 {@code ops_files}，每个文件的
 * 内容存 {@code ops_file_content:<ref>}（配置了主密钥时 AES-GCM 加密）。内容不落任务存储，
 * 所以容量靠 {@link #MAX_FILES} 管住：100 × 256KiB 封顶；淘汰时跳过仍被未结束任务引用的文件。</p>
 */
public class OpsFileStore {

    /** 日志。 */
    private static final Logger LOG = LoggerFactory.getLogger(OpsFileStore.class);

    /** 文件索引配置命名空间。 */
    public static final String NAMESPACE = "ops_files";
    /** 单个文件内容配置命名空间前缀。 */
    public static final String CONTENT_NAMESPACE_PREFIX = "ops_file_content:";
    /** 保留的上传文件数上限。 */
    public static final int MAX_FILES = 100;
    /** 单次分发的文件大小上限（256KiB）。 */
    public static final int MAX_BYTES = 256 << 10;

    /** 读取到的文件内容与其元信息。 */
    public record Content(byte[] data, OpsFileRecord record) {
    }

    /** 索引文档结构。 */
    private static class Snapshot {
        /** 文件元信息列表。 */
        public List<OpsFileRecord> files = new ArrayList<>();
        /** 引用号自增序号。 */
        public long seq;
    }

    /** 配置文档存储。 */
    private final ConfigDocumentStore documents;
    /** 内容加密密钥（可为 null 表示明文）。 */
    private final byte[] key;
    /** 时钟（便于测试注入）。 */
    private final LongSupplier now;
    /** 索引持久化器。 */
    private final ConfigDocumentPersister indexPersister;
    /** JSON 序列化器。 */
    private final ObjectMapper om = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    /** 并发保护锁。 */
    private final Object lock = new Object();
    /** 引用号 -> 文件元信息（保持插入顺序）。 */
    private final Map<String, OpsFileRecord> files = new LinkedHashMap<>();
    /** 已分配的最大引用序号。 */
    private long seq;
    /** 加载索引失败时记录异常，禁止后续覆盖写入。 */
    private Exception loadError;

    /** 创建 OpsFileStore 实例，接收ConfigDocumentStore、byte[]。 */
    public OpsFileStore(ConfigDocumentStore documents, byte[] key) {
        this(documents, key, System::currentTimeMillis);
    }

    /** 创建 OpsFileStore 实例，接收ConfigDocumentStore、byte[]、LongSupplier。 */
    public OpsFileStore(ConfigDocumentStore documents, byte[] key, LongSupplier now) {
        this.documents = documents;
        this.key = key;
        this.now = now == null ? System::currentTimeMillis : now;
        this.indexPersister = new ConfigDocumentPersister(documents, NAMESPACE, null, "json");
        load();
    }

    /** 返回启动时加载索引的错误（无错误为 null）。 */
    public Exception loadError() {
        return loadError;
    }

    /** 从配置文档加载索引，丢弃内容已不存在的引用；解析失败时清空并禁止写入。 */
    private void load() {
        byte[] data;
        try {
            data = indexPersister.load();
        } catch (RuntimeException e) {
            loadError = e;
            LOG.error("读取操作文件索引失败，已禁止写入以免覆盖原数据", e);
            return;
        }
        if (data == null) {
            return;
        }
        try {
            Snapshot snap = om.readValue(data, Snapshot.class);
            if (snap == null) {
                return;
            }
            if (snap.files != null) {
                for (OpsFileRecord r : snap.files) {
                    if (r == null || r.ref() == null || r.ref().isBlank()) {
                        continue;
                    }
                    // 内容不在的引用一并丢掉：留着它只会让一条任务在领取时才失败。
                    if (!documents.exists(contentNamespace(r.ref()))) {
                        continue;
                    }
                    files.put(r.ref(), r);
                }
            }
            seq = snap.seq;
        } catch (RuntimeException | java.io.IOException e) {
            files.clear();
            seq = 0;
            loadError = e;
            LOG.error("解析操作文件索引失败，已禁止写入以免覆盖原数据", e);
        }
    }

    /**
     * 保存一个上传的文件并返回引用记录。
     *
     * @param inUse 淘汰保护（返回 true 表示该引用仍被未结束任务占用，不能删）；可为 null
     */
    public OpsFileRecord save(String name, byte[] content, String by, Predicate<String> inUse) {
        if (content == null) {
            content = new byte[0];
        }
        if (content.length == 0) {
            throw new IllegalArgumentException("文件内容为空，拒绝分发（如确实要清空，请分发一个只有注释/换行的文件）");
        }
        if (content.length > MAX_BYTES) {
            throw new IllegalArgumentException("文件大小 " + content.length + " 字节超过单次分发上限 "
                    + (MAX_BYTES >> 10) + " KiB：大文件请分批或改用其它方式");
        }
        String sum = sha256Hex(content);
        String uploader = by == null || by.isBlank() ? null : by;
        synchronized (lock) {
            if (loadError != null) {
                throw new IllegalStateException("读取操作文件索引失败，拒绝覆盖写入以免覆盖原数据: "
                        + loadError.getMessage());
            }
            long next = seq + 1;
            String ref = "obf-" + next;
            OpsFileRecord rec = new OpsFileRecord(ref, sanitizeFileName(name), content.length, sum,
                    now.getAsLong(), uploader);
            // 先落内容再记索引：反过来的话，索引里会出现一个没有内容的引用，
            // 而那条任务会在领取时才失败——问题暴露得太晚。
            try {
                contentPersister(ref).save(content, by == null ? "" : by);
            } catch (RuntimeException e) {
                throw new IllegalStateException("写入操作文件失败: " + e.getMessage(), e);
            }
            seq = next;
            files.put(ref, rec);
            for (String removed : prune(inUse)) {
                try {
                    documents.delete(contentNamespace(removed));
                } catch (RuntimeException e) {
                    LOG.warn("删除被淘汰的操作文件内容失败: ref={}", removed, e);
                }
            }
            persist();
            return rec;
        }
    }

    /** 读取某个引用的内容与元信息；引用不存在或内容不可读时返回 null。 */
    public Content content(String ref) {
        if (ref == null || ref.isBlank()) {
            return null;
        }
        OpsFileRecord rec;
        synchronized (lock) {
            rec = files.get(ref);
        }
        if (rec == null) {
            return null;
        }
        try {
            byte[] data = contentPersister(ref).load();
            if (data == null) {
                return null;
            }
            return new Content(data, rec);
        } catch (RuntimeException e) {
            LOG.warn("读取操作文件内容失败: ref={}", ref, e);
            return null;
        }
    }

    /** 返回引用对应的元信息（不含内容）；不存在返回 null。 */
    public OpsFileRecord get(String ref) {
        if (ref == null) {
            return null;
        }
        synchronized (lock) {
            return files.get(ref);
        }
    }

    /** 全部已上传文件（新上传的在前；同一时刻按引用号倒序）。 */
    public List<OpsFileRecord> list() {
        synchronized (lock) {
            List<OpsFileRecord> out = new ArrayList<>(files.values());
            out.sort(Comparator.comparingLong(OpsFileRecord::uploadedAt).reversed()
                    .thenComparing(OpsFileRecord::ref, Comparator.reverseOrder()));
            return out;
        }
    }

    /** 淘汰最老的文件直到回到上限之内，返回被淘汰的引用。调用方需持有 lock。 */
    private List<String> prune(Predicate<String> inUse) {
        if (files.size() <= MAX_FILES) {
            return List.of();
        }
        List<OpsFileRecord> recs = new ArrayList<>(files.values());
        recs.sort(Comparator.comparingLong(OpsFileRecord::uploadedAt)
                .thenComparing(OpsFileRecord::ref));
        List<String> removed = new ArrayList<>();
        for (OpsFileRecord r : recs) {
            if (files.size() <= MAX_FILES) {
                break;
            }
            if (inUse != null && inUse.test(r.ref())) {
                continue;
            }
            files.remove(r.ref());
            removed.add(r.ref());
        }
        return removed;
    }

    /** 持久化索引快照；失败仅告警不抛出。 */
    private void persist() {
        Snapshot snap = new Snapshot();
        snap.seq = seq;
        snap.files = new ArrayList<>(files.values());
        snap.files.sort(Comparator.comparing(OpsFileRecord::ref));
        try {
            indexPersister.save(om.writeValueAsBytes(snap), "beichen");
        } catch (RuntimeException | java.io.IOException e) {
            LOG.warn("保存操作文件索引失败", e);
        }
    }

    /** 获取指定文件内容的持久化器（配置了密钥时加密）。 */
    private ConfigDocumentPersister contentPersister(String ref) {
        return new ConfigDocumentPersister(documents, contentNamespace(ref), key, "json");
    }

    /** 文件内容对应的配置命名空间。 */
    static String contentNamespace(String ref) {
        return CONTENT_NAMESPACE_PREFIX + ref;
    }

    /** 归一化展示用的文件名：只用于展示，名字永不参与路径拼接。 */
    static String sanitizeFileName(String name) {
        String s = name == null ? "" : name.replace('\\', '/');
        while (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        String base;
        if ("/".equals(s)) {
            base = "/";
        } else {
            int idx = s.lastIndexOf('/');
            base = idx >= 0 ? s.substring(idx + 1) : s;
            if (base.isEmpty()) {
                base = ".";
            }
        }
        base = base.strip();
        StringBuilder sb = new StringBuilder(base.length());
        base.codePoints().forEach(cp -> {
            if (cp >= 0x20 && cp != 0x7f) {
                sb.appendCodePoint(cp);
            }
        });
        String cleaned = sb.toString();
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned) || "/".equals(cleaned)) {
            return "未命名文件";
        }
        if (cleaned.codePointCount(0, cleaned.length()) > 128) {
            cleaned = cleaned.substring(0, cleaned.offsetByCodePoints(0, 128));
        }
        return cleaned;
    }

    /** 计算内容 SHA-256 十六进制摘要。 */
    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
