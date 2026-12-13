package com.inspur.beichen.lang;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LanguageConfigTest {

    @Test
    void parsesGoDurationsIncludingDaysAndMicros() {
        assertEquals(Duration.ofSeconds(90), GoDuration.parse("1m30s"));
        assertEquals(Duration.ofDays(1).plusHours(2), GoDuration.parse("1d2h"));
        assertEquals(Duration.ofMillis(1500), GoDuration.parse("1500ms"));
        assertEquals(Duration.ofNanos(1000), GoDuration.parse("1µs"));
        assertEquals(Duration.ofNanos(1000), GoDuration.parse("1μs"));
        assertEquals(Duration.ofSeconds(-90), GoDuration.parse("-1m30s"));
    }

    @Test
    void rejectsInvalidDurations() {
        assertThrows(IllegalArgumentException.class, () -> GoDuration.parse("10x"));
        assertThrows(IllegalArgumentException.class, () -> GoDuration.parse(""));
        assertThrows(IllegalArgumentException.class, () -> GoDuration.parse("1h30"));
    }

    @Test
    void rejectsRe2UnsupportedRegex() {
        assertNotNull(RegexValidator.compile("^error.*", 64));
        assertThrows(IllegalArgumentException.class, () -> RegexValidator.compile("(?=x)y", 64));
        assertThrows(IllegalArgumentException.class, () -> RegexValidator.compile("(a)\\1", 64));
        assertThrows(IllegalArgumentException.class, () -> RegexValidator.compile("a".repeat(65), 64));
    }

    @Test
    void rendersNotificationTemplateFieldsAndIfElse() {
        Map<String, Object> data = Map.of(
                "node", "web-01",
                "severity", "critical",
                "detail", Map.of("metric", "cpu_usage"));

        String out = NotificationTemplate.render(
                "节点 {{.node}}：{{if .severity}}告警{{else}}恢复{{end}}，指标 {{.detail.metric}}", data);

        assertEquals("节点 web-01：告警，指标 cpu_usage", out);
    }

    @Test
    void rendersMissingFieldsAsEmpty() {
        String out = NotificationTemplate.render("{{.missing}}{{if .missing}}有{{else}}无{{end}}", Map.of());
        assertEquals("无", out);
    }
}
