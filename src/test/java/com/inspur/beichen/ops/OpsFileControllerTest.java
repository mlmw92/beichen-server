package com.inspur.beichen.ops;

import com.inspur.beichen.TestDb;
import com.inspur.beichen.audit.AuditEvent;
import com.inspur.beichen.audit.AuditStore;
import com.inspur.beichen.auth.AuthPrincipal;
import com.inspur.beichen.auth.RequirePermission;
import com.inspur.beichen.auth.Scope;
import com.inspur.beichen.configdoc.ConfigDocumentStore;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 文件上传与列举接口：记录、审计、大小校验与权限门控。 */
class OpsFileControllerTest {

    private ConfigDocumentStore docs;
    private OpsService ops;
    private AuditStore audit;
    private OpsFileController controller;
    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = TestDb.newJdbc();
        docs = new ConfigDocumentStore(jdbc);
        ops = new OpsService(new OpsStore(jdbc));
        ops.setFileStore(new OpsFileStore(docs, null, now::get));
        audit = new AuditStore(jdbc, null, "");
        controller = new OpsFileController(ops, audit);
    }

    @Test
    void uploadReturnsRecordAndAudits() {
        byte[] content = "server {\n  listen 8080;\n}\n".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile file = new MockMultipartFile("file", "nginx.conf", "text/plain", content);

        ResponseEntity<?> res = controller.upload(file, principal("ops1", "ops:exec"), request());

        assertEquals(201, res.getStatusCode().value());
        OpsFileRecord rec = (OpsFileRecord) res.getBody();
        assertNotNull(rec);
        assertEquals("obf-1", rec.ref());
        assertEquals("nginx.conf", rec.name());
        assertEquals(content.length, rec.size());
        assertEquals(sha256Hex(content), rec.sha256());
        assertEquals("ops1", rec.uploadedBy());

        AuditEvent event = audit.list(20, null, "management").stream()
                .filter(e -> "ops.file.upload".equals(e.action)).findFirst().orElse(null);
        assertNotNull(event, "上传必须留审计");
        assertEquals("ops1", event.user);
        assertTrue(event.detail.contains("obf-1"));
        assertTrue(event.detail.contains("nginx.conf"));
        assertTrue(event.detail.contains(rec.sha256()));
    }

    @Test
    void uploadRejectsEmptyOversizeAndMissingFile() {
        ResponseEntity<?> empty = controller.upload(
                new MockMultipartFile("file", "empty.conf", "text/plain", new byte[0]),
                principal("ops1", "ops:exec"), request());
        assertEquals(400, empty.getStatusCode().value());
        assertTrue(String.valueOf(body(empty).get("error")).contains("文件内容为空"));

        ResponseEntity<?> big = controller.upload(
                new MockMultipartFile("file", "big.bin", "application/octet-stream",
                        new byte[OpsFileStore.MAX_BYTES + 1]),
                principal("ops1", "ops:exec"), request());
        assertEquals(400, big.getStatusCode().value());
        assertTrue(String.valueOf(body(big).get("error")).contains("上限"));

        ResponseEntity<?> missing = controller.upload(null, principal("ops1", "ops:exec"), request());
        assertEquals(400, missing.getStatusCode().value());
        assertTrue(String.valueOf(body(missing).get("error")).contains("缺少上传文件"));
    }

    @Test
    void listReturnsEmptyArrayWhenNoFiles() {
        ResponseEntity<?> empty = controller.list(principal("u1", "ops:read"));
        assertEquals(200, empty.getStatusCode().value());
        Object files = body(empty).get("files");
        assertNotNull(files, "没有文件时应返回空数组而不是 null");
        assertTrue(((List<?>) files).isEmpty());

        controller.upload(new MockMultipartFile("file", "a.conf", "text/plain", "x".getBytes(StandardCharsets.UTF_8)),
                principal("ops1", "ops:exec"), request());
        ResponseEntity<?> after = controller.list(principal("u1", "ops:read"));
        @SuppressWarnings("unchecked")
        List<OpsFileRecord> records = (List<OpsFileRecord>) body(after).get("files");
        assertEquals(1, records.size());
        assertEquals("obf-1", records.get(0).ref());
    }

    @Test
    void uploadReturns503WhenFileStoreDisabled() {
        OpsService noFiles = new OpsService(new OpsStore(TestDb.newJdbc()));
        OpsFileController c2 = new OpsFileController(noFiles, null);

        ResponseEntity<?> res = c2.upload(
                new MockMultipartFile("file", "a.conf", "text/plain", "x".getBytes(StandardCharsets.UTF_8)),
                principal("ops1", "ops:exec"), request());

        assertEquals(503, res.getStatusCode().value());
        assertTrue(String.valueOf(body(res).get("error")).contains("下行操作通道未启用"));
    }

    @Test
    void multipartParseErrorsDoNotClaim256KiBLimit() {
        ResponseEntity<?> tooLarge = controller.tooLarge(new MaxUploadSizeExceededException(512L * 1024 * 1024));
        assertEquals(400, tooLarge.getStatusCode().value());
        String tooLargeMsg = String.valueOf(body(tooLarge).get("error"));
        assertTrue(tooLargeMsg.contains("上传大小上限"));
        assertFalse(tooLargeMsg.contains("256 KiB"));

        ResponseEntity<?> bad = controller.badMultipart(new MultipartException("bad boundary"));
        assertEquals(400, bad.getStatusCode().value());
        String badMsg = String.valueOf(body(bad).get("error"));
        assertTrue(badMsg.contains("请求格式不合法") || badMsg.contains("bad boundary"));
        assertFalse(badMsg.contains("256 KiB"));
    }

    @Test
    void uploadRequiresOpsExecAndListRequiresOpsRead() throws Exception {
        RequirePermission upload = OpsFileController.class
                .getMethod("upload", MultipartFile.class, AuthPrincipal.class, HttpServletRequest.class)
                .getAnnotation(RequirePermission.class);
        assertNotNull(upload);
        assertEquals("ops:exec", upload.value());

        RequirePermission list = OpsFileController.class
                .getMethod("list", AuthPrincipal.class)
                .getAnnotation(RequirePermission.class);
        assertNotNull(list);
        assertEquals("ops:read", list.value());
    }

    private static AuthPrincipal principal(String user, String... perms) {
        return new AuthPrincipal(user, user, List.of(), List.of(perms), Scope.global(), 0);
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/v1/ops/files");
        r.setRemoteAddr("10.9.8.7:4567");
        return r;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> r) {
        return (Map<String, Object>) r.getBody();
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
