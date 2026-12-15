package com.inspur.beichen.auth;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.ArrayList;
import java.util.List;

/** 角色实体：权限点集合与节点/资产数据范围。 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class Role {

    /** 角色名称（唯一）。 */
    public String name;
    /** 是否为内置角色；内置角色不可修改或删除。 */
    public boolean builtin;
    /** 角色说明。 */
    public String description = "";
    /** 权限点 key 列表。 */
    public List<String> permissions = new ArrayList<>();
    /** 范围模式：global 或 restricted。 */
    public String scopeMode = Scope.GLOBAL;
    /** 受限模式下可见的节点分组。 */
    public List<String> scopeGroups = new ArrayList<>();
    /** 资产范围模式：all 或 limited。 */
    public String assetMode;
    /** 资产范围标签选择器列表。 */
    public List<Scope.AssetScope> assetLabels = new ArrayList<>();
    /** 创建人。 */
    public String createdBy;

    /** 把角色上的范围字段组装为 Scope 对象，空值回退为全局范围。 */
    public Scope roleScope() {
        Scope s = new Scope();
        s.mode = scopeMode == null || scopeMode.isBlank() ? Scope.GLOBAL : scopeMode;
        s.groups = scopeGroups == null ? new ArrayList<>() : new ArrayList<>(scopeGroups);
        s.assetMode = assetMode;
        s.assetLabels = assetLabels == null ? new ArrayList<>() : new ArrayList<>(assetLabels);
        return s;
    }
}
