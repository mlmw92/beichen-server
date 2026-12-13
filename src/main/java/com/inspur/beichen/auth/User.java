package com.inspur.beichen.auth;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class User {

    public static final String ENABLED = "enabled";
    public static final String DISABLED = "disabled";

    public String username;
    public String displayName = "";
    public String passwordHash;
    public List<String> roles = new ArrayList<>();
    public Scope scope = Scope.global();
    public String status = ENABLED;
    public long tokenVersion;
    public String createdBy = "";
    public Instant createdAt;
    public Instant lastLoginAt;
    public String lastLoginIp = "";

    public boolean enabled() {
        return ENABLED.equals(status);
    }
}
