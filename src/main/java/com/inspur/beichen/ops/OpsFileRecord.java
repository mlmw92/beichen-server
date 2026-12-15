package com.inspur.beichen.ops;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 已上传文件的元信息（不含内容），与英招 {@code ops.FileRecord} 字段一致。
 *
 * <p>它会被快照进任务记录（{@link OpsTask#file}），让“当时分发的是哪个文件”在内容被淘汰后
 * 仍然可查——审计价值就在这里，因此这几个字段是刻意冗余的。</p>
 */
/**
 * 已上传文件元信息。
 *
 * @param ref        文件引用号（obf-<序号>）
 * @param name       文件名
 * @param size       字节数
 * @param sha256     内容 SHA-256
 * @param uploadedAt 上传时间
 * @param uploadedBy 上传者
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OpsFileRecord(String ref, String name, long size, String sha256,
                            long uploadedAt, String uploadedBy) {
}
