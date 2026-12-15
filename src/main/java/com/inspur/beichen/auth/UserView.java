package com.inspur.beichen.auth;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.time.Instant;
import java.util.List;

/** 用户对外视图：绝不包含 password_hash。 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record UserView(String username, String displayName, List<String> roles,
                       Scope scope, String status, long tokenVersion,
                       String createdBy, Instant createdAt, Instant lastLoginAt, String lastLoginIp) {

    /** 把用户实体转换为不含密码哈希的对外视图。 */
    public static UserView of(User u) {
        return new UserView(u.username, u.displayName, u.roles, u.scope, u.status,
                u.tokenVersion, u.createdBy, u.createdAt, u.lastLoginAt, u.lastLoginIp);
    }
}
