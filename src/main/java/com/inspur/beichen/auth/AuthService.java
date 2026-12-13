package com.inspur.beichen.auth;

import com.inspur.beichen.config.LegacyConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;

@Service
public class AuthService {

    private final LegacyConfig.Auth config;
    private final TokenService tokens;
    private final AuthStore users;

    public AuthService(LegacyConfig.Auth config, TokenService tokens) {
        this(config, tokens, null);
    }

    @Autowired
    public AuthService(LegacyConfig.Auth config, TokenService tokens, AuthStore users) {
        this.config = config;
        this.tokens = tokens;
        this.users = users;
    }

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

    public String issueToken(AuthPrincipal principal) {
        return tokens.generate(principal.username(), principal.tokenVersion(),
                System.currentTimeMillis() / 1000 + 24 * 3600);
    }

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

    public boolean enabled() {
        return config.enabled();
    }

    public void touchLogin(String username, String ip) {
        if (users != null) {
            users.touchLogin(username, ip);
        }
    }
}
