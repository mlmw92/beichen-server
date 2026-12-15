package com.inspur.beichen.auth;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 用户实体：账号、密码哈希、角色、数据范围与登录状态。 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class User {

    /** 状态：启用。 */
    public static final String ENABLED = "enabled";
    /** 状态：禁用。 */
    public static final String DISABLED = "disabled";

    /** 用户名（登录名，唯一）。 */
    public String username;
    /** 显示名。 */
    public String displayName = "";
    /** 加盐密码哈希（sm3:<salt>:<digest>）。 */
    public String passwordHash;
    /** 绑定的角色名列表。 */
    public List<String> roles = new ArrayList<>();
    /** 用户级数据范围。 */
    public Scope scope = Scope.global();
    /** 账号状态：enabled/disabled。 */
    public String status = ENABLED;
    /** 令牌版本；改密、禁用或重置时递增使旧令牌失效。 */
    public long tokenVersion;
    /** 创建人。 */
    public String createdBy = "";
    /** 创建时间。 */
    public Instant createdAt;
    /** 最近登录时间。 */
    public Instant lastLoginAt;
    /** 最近登录 IP。 */
    public String lastLoginIp = "";

    /** 账号是否处于启用状态。 */
    public boolean enabled() {
        return ENABLED.equals(status);
    }
}
