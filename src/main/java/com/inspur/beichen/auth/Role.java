package com.inspur.beichen.auth;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class Role {

    public String name;
    public boolean builtin;
    public String description = "";
    public List<String> permissions = new ArrayList<>();
    public String scopeMode = Scope.GLOBAL;
    public List<String> scopeGroups = new ArrayList<>();
    public String assetMode;
    public List<Scope.AssetScope> assetLabels = new ArrayList<>();
    public String createdBy;

    public Scope roleScope() {
        Scope s = new Scope();
        s.mode = scopeMode == null || scopeMode.isBlank() ? Scope.GLOBAL : scopeMode;
        s.groups = scopeGroups == null ? new ArrayList<>() : new ArrayList<>(scopeGroups);
        s.assetMode = assetMode;
        s.assetLabels = assetLabels == null ? new ArrayList<>() : new ArrayList<>(assetLabels);
        return s;
    }
}
