package com.inspur.beichen.web;

import com.inspur.beichen.config.LegacyConfig;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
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

    private final String webDir;

    public WebUiConfig(ObjectProvider<LegacyConfig> cfg) {
        LegacyConfig config = cfg.getIfAvailable();
        this.webDir = config == null || config.webDir() == null ? "" : config.webDir().trim();
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        if (webDir.isEmpty()) {
            return;
        }
        Path dir = Path.of(webDir).toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) {
            return;
        }
        String location = dir.toUri().toString();
        registry.addResourceHandler("/**")
                .addResourceLocations(location)
                .resourceChain(true)
                .addResolver(new PathResourceResolver() {
                    @Override
                    protected Resource getResource(String resourcePath, Resource location) throws java.io.IOException {
                        Resource requested = location.createRelative(resourcePath);
                        if (requested.exists() && requested.isReadable()) {
                            return requested;
                        }
                        if (resourcePath.contains(".")) {
                            return null;
                        }
                        Resource index = location.createRelative("index.html");
                        return index.exists() && index.isReadable() ? index : null;
                    }
                });
    }
}
