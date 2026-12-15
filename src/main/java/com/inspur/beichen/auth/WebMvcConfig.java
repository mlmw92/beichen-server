package com.inspur.beichen.auth;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** MVC 配置：把权限拦截器挂到 /api/** 路径。 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    /** 权限拦截器。 */
    private final PermissionInterceptor permissionInterceptor;

    /** 注入权限拦截器。 */
    public WebMvcConfig(PermissionInterceptor permissionInterceptor) {
        this.permissionInterceptor = permissionInterceptor;
    }

    /** 注册权限拦截器，仅作用于 API 路径。 */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(permissionInterceptor).addPathPatterns("/api/**");
    }
}
