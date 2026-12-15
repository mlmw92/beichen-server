package com.inspur.beichen.ops;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 随 file.push 指令下发给 Agent 的文件内容（与英招 {@code model.OpsFileBlob} 对齐）。
 *
 * <p>它只出现在领取时注入的那一份下发副本里，绝不落任务存储：任务存储每次状态流转都整体
 * 重写，把文件内容写进去会让它以“条数 × 文件大小”的量级膨胀。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OpsFileBlob(String name, long size, String sha256, String content) {
}
