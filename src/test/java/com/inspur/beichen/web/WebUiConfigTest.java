package com.inspur.beichen.web;

import com.inspur.beichen.config.LegacyConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.UrlResource;
import org.springframework.core.io.Resource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WebUiConfigTest {

    @Test
    void rootFallsBackToIndexHtml(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("index.html"), "<html>ok</html>");

        Resource r = WebUiConfig.resolve(new UrlResource(dir.toUri()), "");

        assertNotNull(r);
        assertEquals("index.html", r.getFilename());
    }

    @Test
    void existingAssetIsServed(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("app.js"), "console.log(1)");

        Resource r = WebUiConfig.resolve(new UrlResource(dir.toUri()), "app.js");

        assertNotNull(r);
        assertEquals("app.js", r.getFilename());
    }

    @Test
    void missingAssetReturnsNull(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("index.html"), "<html>ok</html>");

        assertNull(WebUiConfig.resolve(new UrlResource(dir.toUri()), "missing.js"));
    }

    @Test
    void extensionlessRouteFallsBackToIndex(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("index.html"), "<html>ok</html>");

        Resource r = WebUiConfig.resolve(new UrlResource(dir.toUri()), "hosts");

        assertNotNull(r);
        assertEquals("index.html", r.getFilename());
    }

    @Test
    void directoryPathIsNotServedAsFile(@TempDir Path dir) throws Exception {
        Files.createDirectory(dir.resolve("assets"));
        Files.writeString(dir.resolve("index.html"), "<html>ok</html>");

        Resource r = WebUiConfig.resolve(new UrlResource(dir.toUri()), "assets");

        assertNotNull(r);
        assertEquals("index.html", r.getFilename());
    }

    @Test
    void rootPathServesIndexThroughMvc(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("index.html"), "<html>ok</html>");
        LegacyConfig cfg = new LegacyConfig(null, null, null, null, null, null, null, dir.toString(), 0);

        AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext();
        WebMvcTestSupport.legacyConfig = cfg;
        ctx.register(WebUiConfig.class, WebMvcTestSupport.class);
        ctx.setServletContext(new MockServletContext());
        ctx.refresh();
        try {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx).build();
            mvc.perform(get("/"))
                    .andExpect(status().isOk())
                    .andExpect(forwardedUrl("/index.html"));
            mvc.perform(get("/index.html"))
                    .andExpect(status().isOk())
                    .andExpect(content().string("<html>ok</html>"));
        } finally {
            ctx.close();
        }
    }

    @Configuration
    @EnableWebMvc
    static class WebMvcTestSupport {

        static LegacyConfig legacyConfig;

        @org.springframework.context.annotation.Bean
        LegacyConfig legacyConfig() {
            return legacyConfig;
        }

        @org.springframework.context.annotation.Bean
        org.springframework.web.servlet.view.InternalResourceViewResolver viewResolver() {
            return new org.springframework.web.servlet.view.InternalResourceViewResolver();
        }
    }
}
