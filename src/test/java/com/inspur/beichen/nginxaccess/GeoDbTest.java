package com.inspur.beichen.nginxaccess;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** IP 地理库加载、校验、热替换与归属地解析测试。 */
class GeoDbTest {

    @TempDir
    Path tmp;

    /** 读取随程序打包的内置 ip2region v4 库。 */
    static byte[] builtinBytes() throws Exception {
        try (InputStream in = GeoDbTest.class.getResourceAsStream("/geoip/ip2region_v4.xdb")) {
            assertNotNull(in, "缺少内置地理库资源 /geoip/ip2region_v4.xdb");
            return in.readAllBytes();
        }
    }

    @Test
    void loadsBuiltinLibraryAndSearchesRawRegion() throws Exception {
        GeoDb db = new GeoDb("");
        GeoDb.DBInfo info = db.info();
        assertEquals("builtin", info.source());
        assertTrue(info.loaded());
        assertTrue(info.size() > 1024);
        assertEquals(64, info.sha256().length());
        assertTrue(db.searchRaw("114.114.114.114").contains("中国|江苏省"));

        Geo.Location loc = db.search("114.114.114.114");
        assertEquals("中国", loc.country());
        assertEquals("China", loc.countryEn());
        assertEquals("江苏", loc.province());
        assertEquals("南京", loc.city());
        assertEquals("中国 江苏 南京", db.compactLocation("114.114.114.114"));
    }

    @Test
    void mapsForeignAndReservedAddressesLikeGoVersion() {
        GeoDb db = new GeoDb("");
        Geo.Location foreign = db.search("8.8.8.8");
        assertEquals("美国", foreign.country());
        assertEquals("United States", foreign.countryEn());
        assertEquals("California", foreign.province());
        assertEquals("", foreign.city());

        Geo.Location reserved = db.search("127.0.0.1");
        assertEquals("", reserved.country());
        assertEquals("", reserved.province());
        assertEquals("", reserved.city());

        Geo.Location invalid = db.search("not-an-ip");
        assertEquals("", invalid.country());
        assertEquals("", db.compactLocation("not-an-ip"));
    }

    @Test
    void loadsExistingOverrideFileAsCustomAndFallsBackOnMissingOrCorrupt() throws Exception {
        Path path = tmp.resolve("geoip/ip2region_v4.xdb");
        Files.createDirectories(path.getParent());
        Files.write(path, builtinBytes());

        GeoDb custom = new GeoDb(path.toString());
        assertEquals("custom", custom.info().source());
        assertEquals(path.toString(), custom.info().path());
        assertFalse(custom.info().updatedAt() == null || custom.info().updatedAt().isBlank());
        assertTrue(custom.searchRaw("223.5.5.5").contains("中国|浙江省"));

        // 文件不存在：回退内置库，不视为加载失败
        GeoDb missing = new GeoDb(tmp.resolve("absent.xdb").toString());
        assertEquals("builtin", missing.info().source());
        assertTrue(missing.info().loaded());
        assertEquals("", missing.info().error());

        // 文件损坏：回退内置库
        Path bad = tmp.resolve("bad.xdb");
        Files.write(bad, new byte[2048]);
        GeoDb corrupt = new GeoDb(bad.toString());
        assertEquals("builtin", corrupt.info().source());
        assertTrue(corrupt.info().loaded());
        assertTrue(corrupt.searchRaw("114.114.114.114").contains("中国"));
    }

    @Test
    void replaceValidatesWritesAndHotSwapsThenResetFallsBack() throws Exception {
        Path path = tmp.resolve("geoip/ip2region_v4.xdb");
        GeoDb db = new GeoDb(path.toString());
        assertEquals("builtin", db.info().source());

        // 过小文件被拒绝，原库保持不变
        IllegalArgumentException small = assertThrows(IllegalArgumentException.class,
                () -> db.replace(new byte[100]));
        assertTrue(small.getMessage().contains("文件过小"));
        assertEquals("builtin", db.info().source());

        // 长度足够但非 xdb 内容被拒绝
        IllegalArgumentException invalid = assertThrows(IllegalArgumentException.class,
                () -> db.replace(new byte[2048]));
        assertTrue(invalid.getMessage().contains("不是有效的 ip2region v4 xdb 文件"));
        assertEquals("builtin", db.info().source());

        // 合法 xdb：写入覆盖文件并立即生效
        byte[] data = builtinBytes();
        GeoDb.DBInfo after = db.replace(data);
        assertEquals("custom", after.source());
        assertEquals(path.toString(), after.path());
        assertEquals(data.length, after.size());
        assertTrue(Files.exists(path));
        assertArrayEquals(data, Files.readAllBytes(path));
        assertTrue(after.updatedAt() != null && !after.updatedAt().isBlank());
        assertEquals("custom", db.info().source());

        // 重置：删除覆盖文件并回退内置库
        GeoDb.DBInfo reset = db.reset();
        assertEquals("builtin", reset.source());
        assertFalse(Files.exists(path));
        assertEquals("builtin", db.info().source());
    }

    @Test
    void replaceWithoutOverridePathFails() throws Exception {
        GeoDb db = new GeoDb("");
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> db.replace(builtinBytes()));
        assertTrue(ex.getMessage().contains("未配置 IP 地理库存放路径"));
    }

    @Test
    void invalidIpThrowsOnRawSearch() {
        GeoDb db = new GeoDb("");
        assertThrows(Exception.class, () -> db.searchRaw("not-an-ip"));
    }
}
