package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;

/**
 * 升级包 manifest.json。
 *
 * <p>位于 tar.gz 解压根目录；未知字段忽略，便于前后版本兼容。</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class UpgradeManifest {

    /** 升级包目标版本（SemVer）。 */
    public String version;
    /** 最低兼容的当前版本；为空表示不限制，Go 版 snake_case 与历史 camelCase 均接受。 */
    @JsonProperty("previous_version_min")
    @JsonAlias("previousVersionMin")
    public String previousVersionMin;
    /** 升级说明，原样展示给操作者。 */
    public String notes;
    /** 包内组件清单；为空时仍允许上传，但应用不会替换任何组件。 */
    public List<UpgradeComponent> components = new ArrayList<>();
}
