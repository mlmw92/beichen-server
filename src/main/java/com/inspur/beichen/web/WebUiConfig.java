package com.inspur.beichen.web;

import com.inspur.beichen.config.ServerConfig;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 同源托管既有 Vue 构建产物（webDir）。找不到的、无扩展名的路径回退到
 * index.html，交给前端路由处理；带扩展名的静态资源缺失时返回 404，
 * 避免把 HTML 当作 JS/CSS 返回。
 */
@Configuration
public class WebUiConfig implements WebMvcConfigurer {

    /** 前端构建产物目录（可为空，表示不托管前端）。 */
    private final String webDir;

    /** 从配置读取 webDir；配置缺失时视为未配置。 */
    public WebUiConfig(ObjectProvider<ServerConfig> cfg) {
        ServerConfig config = cfg.getIfAvailable();
        this.webDir = config == null || config.webDir() == null ? "" : config.webDir().trim();
    }

    /** 当 webDir 存在时把 /** 映射到该目录，并挂载支持 SPA 回退的资源解析器。 */
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String location = uiLocation();
        if (location == null) {
            return;
        }
        registry.addResourceHandler("/**")
                .addResourceLocations(location)
                // 前端每次发版都会替换 index.html 与带哈希的资源名，要求浏览器回源校验，
                // 避免部署后仍展示旧页面（内容未变时由 Last-Modified 走 304）。
                .setCacheControl(CacheControl.noCache())
                .resourceChain(true)
                .addResolver(new PathResourceResolver() {
                    /** 资源不存在时尝试 SPA 回退到 index.html。 */
                    @Override
                    protected Resource getResource(String resourcePath, Resource location) throws java.io.IOException {
                        return resolve(location, resourcePath);
                    }
                });
    }

    /**
     * 根路径必须单独映射：AntPathMatcher 对 "/**" 匹配 "/" 时给出的
     * pathWithinMapping 为空串，ResourceHttpRequestHandler 会直接返回 404，
     * 解析器根本没有机会回退 index.html。转发到 /index.html 交给静态资源处理器。
     */
    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        if (uiLocation() == null) {
            return;
        }
        registry.addViewController("/").setViewName("forward:/index.html");
    }

    /** webDir 存在时返回目录 URI（带尾斜杠），否则 null。 */
    private String uiLocation() {
        if (webDir.isEmpty()) {
            return null;
        }
        Path dir = Path.of(webDir).toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) {
            return null;
        }
        return dir.toUri().toString();
    }

    /**
     * 解析静态资源：只返回真实文件；目录（含根路径的空 resourcePath）不能直接交给 MVC。
     * 无扩展名的路径回退 index.html；带扩展名但缺失的资源返回 null。
     */
    static Resource resolve(Resource location, String resourcePath) throws java.io.IOException {
        Resource requested = location.createRelative(resourcePath);
        if (!resourcePath.isEmpty() && requested.exists() && requested.isReadable() && requested.isFile()) {
            return requested;
        }
        if (resourcePath.contains(".")) {
            return null;
        }
        Resource index = location.createRelative("index.html");
        return index.exists() && index.isReadable() ? index : null;
    }
}
