package com.inspur.beichen.upgrade;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 升级版本号校验与组件路径安全。 */
class UpgradeVersionTest {

    @Test
    void validateVersionForUploadMatchesGoSemantics() {
        assertDoesNotThrow(() -> UpgradeVersion.validateVersionForUpload("1.18.3", "1.19.0", ""));
        assertThrows(UpgradeException.class, () -> UpgradeVersion.validateVersionForUpload("1.19.0", "1.19.0", ""));
        assertThrows(UpgradeException.class, () -> UpgradeVersion.validateVersionForUpload("1.19.0", "1.18.3", ""));
        assertThrows(UpgradeException.class, () -> UpgradeVersion.validateVersionForUpload("1.18.0", "1.19.0", "1.18.1"));
        assertDoesNotThrow(() -> UpgradeVersion.validateVersionForUpload("1.18.3", "1.19.0", "1.18.1"));
        assertDoesNotThrow(() -> UpgradeVersion.validateVersionForUpload("dev", "1.19.0", ""));
        assertDoesNotThrow(() -> UpgradeVersion.validateVersionForUpload("", "1.19.0", ""));
    }

    @Test
    void validateVersionMessagesAndInvalidInputs() {
        UpgradeException lower = assertThrows(UpgradeException.class,
                () -> UpgradeVersion.validateVersionForUpload("1.19.0", "1.18.3", ""));
        assertTrue(lower.getMessage().contains("目标版本 1.18.3 必须高于当前版本 1.19.0"));
        assertTrue(lower.getMessage().contains("降级请使用回退功能"));

        UpgradeException min = assertThrows(UpgradeException.class,
                () -> UpgradeVersion.validateVersionForUpload("1.18.0", "1.19.0", "1.18.1"));
        assertTrue(min.getMessage().contains("当前版本 1.18.0 低于升级包要求的最低版本 1.18.1"));

        assertThrows(UpgradeException.class,
                () -> UpgradeVersion.validateVersionForUpload("1.0.0", "not-a-version", ""));
        assertThrows(UpgradeException.class,
                () -> UpgradeVersion.validateVersionForUpload("1.0.0", "1.0.0-../evil", ""));
        assertThrows(UpgradeException.class,
                () -> UpgradeVersion.validateVersionForUpload("1.0.0", "1.0.0-", ""));
        assertThrows(UpgradeException.class,
                () -> UpgradeVersion.validateVersionForUpload("bad", "1.0.0", ""));
        assertThrows(UpgradeException.class,
                () -> UpgradeVersion.validateVersionForUpload("1.0.0", "1.1.0", "bad"));
    }

    @Test
    void semverPrereleaseAndBuildMetadata() {
        assertThrows(UpgradeException.class, () -> UpgradeVersion.validateVersionForUpload("1.0.0", "1.0.0-rc.1", ""));
        assertDoesNotThrow(() -> UpgradeVersion.validateVersionForUpload("1.0.0-beta.1", "1.0.0", ""));
        assertDoesNotThrow(() -> UpgradeVersion.validateVersionForUpload("1.0.0", "v1.1.0+build.7", ""));
        assertThrows(UpgradeException.class,
                () -> UpgradeVersion.validateVersionForUpload("1.0.0", "1.0.0-beta", ""));
        assertEquals(-1, UpgradeVersion.compareSemanticVersion(
                UpgradeVersion.parseSemanticVersion("1.0.0-alpha"),
                UpgradeVersion.parseSemanticVersion("1.0.0")));
        assertEquals(0, UpgradeVersion.compareSemanticVersion(
                UpgradeVersion.parseSemanticVersion("v1.2.3+build"),
                UpgradeVersion.parseSemanticVersion("1.2.3")));
    }

    @Test
    void safeComponentPathRejectsTraversalAndAbsolutePaths() {
        Path root = Path.of("/tmp/unpacked").toAbsolutePath();
        assertThrows(UpgradeException.class, () -> UpgradeManager.safeComponentPath(root, "../outside"));
        assertThrows(UpgradeException.class, () -> UpgradeManager.safeComponentPath(root, "/etc/passwd"));
        assertThrows(UpgradeException.class, () -> UpgradeManager.safeComponentPath(root, "  "));
        Path ok = UpgradeManager.safeComponentPath(root, "web/index.html");
        assertEquals(root.resolve("web").resolve("index.html").normalize(), ok);
    }

    @Test
    void sanitizeVersionReplacesPathCharacters() {
        assertEquals("unknown", UpgradeManager.sanitizeVersion("   "));
        assertEquals("1.2.3", UpgradeManager.sanitizeVersion(" 1.2.3 "));
        assertEquals("__etc_passwd", UpgradeManager.sanitizeVersion("../etc/passwd"));
        assertEquals("1.0.0_beta", UpgradeManager.sanitizeVersion("1.0.0 beta"));
    }
}
