package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 已归档（已上传）升级包的记录，用于选择回退到指定版本。
 *
 * <p>归档包文件保存在 {@code <upgrade.dir>/archive/<sanitized-version>.tar.gz}，
 * 本记录保存在 {@code archive.json}。</p>
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class UpgradeArchiveEntry {

    /** 归档记录 ID（8 位十六进制随机串）。 */
    public String id;
    /** 归档版本号。 */
    public String version;
    /** 最近一次上传归档的时间（毫秒时间戳），列表按此倒序。 */
    public long uploadedAt;
    /** 归档 tar.gz 文件字节数。 */
    public long size;
    /** 升级说明（当前上传流程未写入，保留字段兼容 Go 版）。 */
    public String notes;
}
