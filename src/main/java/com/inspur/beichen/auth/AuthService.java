package com.inspur.beichen.auth;

import com.inspur.beichen.config.ServerConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;

/** 认证服务：负责登录校验、令牌签发与校验，并兼容单管理员配置与多用户存储。 */
@Service
public class AuthService {

    /** 认证配置（开关、初始管理员、密钥）。 */
    private final ServerConfig.Auth config;
    /** 无状态令牌服务。 */
    private final TokenService tokens;
    /** 多用户存储；未启用多用户时为 null。 */
    private final AuthStore users;

    /** 不注入多用户存储的构造器（测试/精简模式）。 */
    public AuthService(ServerConfig.Auth config, TokenService tokens) {
        this(config, tokens, null);
    }

    /** Spring 注入构造器。 */
    @Autowired
    public AuthService(ServerConfig.Auth config, TokenService tokens, AuthStore users) {
        this.config = config;
        this.tokens = tokens;
        this.users = users;
    }

    /**
     * 登录校验：认证关闭时直接返回 superAdmin；开启时优先校验多用户存储，
     * 若多用户列表为空则回退到配置中的单管理员账号。
     */
    public Optional<AuthPrincipal> login(String username, String password) {
        if (!config.enabled()) {
            return Optional.of(AuthPrincipal.superAdmin(username == null ? "" : username));
        }
        if (users != null) {
            Optional<AuthPrincipal> p = users.verifyPassword(username, password);
            if (p.isPresent()) {
                return p;
            }
            if (!users.users().isEmpty()) {
                return Optional.empty();
            }
        }
        boolean userOk = MessageDigest.isEqual(
                config.username().getBytes(StandardCharsets.UTF_8),
                (username == null ? "" : username).getBytes(StandardCharsets.UTF_8));
        if (!userOk || !Sm3Password.verify(config.password(), password)) {
            return Optional.empty();
        }
        return Optional.of(AuthPrincipal.superAdmin(config.username()));
    }

    /** 为已认证主体签发 24 小时有效令牌。 */
    public String issueToken(AuthPrincipal principal) {
        return tokens.generate(principal.username(), principal.tokenVersion(),
                System.currentTimeMillis() / 1000 + 24 * 3600);
    }

    /**
     * 校验令牌并还原当前主体：开启多用户时要求用户存在、启用且 tokenVersion 一致；
     * 否则回退校验单管理员用户名。
     */
    public Optional<AuthPrincipal> verify(String token) {
        Optional<TokenService.Verified> verified = tokens.verify(token);
        if (verified.isEmpty()) {
            return Optional.empty();
        }
        TokenService.Verified v = verified.get();
        if (!config.enabled()) {
            return Optional.of(AuthPrincipal.superAdmin(v.username()));
        }
        if (users != null) {
            Optional<User> u = users.findUser(v.username());
            if (u.isEmpty() || !u.get().enabled() || u.get().tokenVersion != v.tokenVersion()) {
                return Optional.empty();
            }
            return Optional.of(users.expand(u.get()));
        }
        if (!config.username().equals(v.username())) {
            return Optional.empty();
        }
        return Optional.of(AuthPrincipal.superAdmin(v.username()));
    }

    /** 是否启用登录认证。 */
    public boolean enabled() {
        return config.enabled();
    }

    /** 记录用户最近登录时间与 IP（仅多用户模式）。 */
    public void touchLogin(String username, String ip) {
        if (users != null) {
            users.touchLogin(username, ip);
        }
    }
}
