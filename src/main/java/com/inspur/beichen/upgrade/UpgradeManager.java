package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Server 自身升级管理器：上传升级包、备份/替换/重启、回滚、归档与历史。
 *
 * <p>行为对齐英招 Go 版 internal/server/upgrade：升级包为 tar.gz，根目录含 manifest.json；
 * 应用时备份当前 server/web/agent/配置文件，按组件声明替换，失败回滚 server/web，
 * 成功后重启服务并记录历史；归档包按版本保留，可显式删除或用于回退。</p>
 */
public class UpgradeManager {

    private static final Logger LOG = LoggerFactory.getLogger(UpgradeManager.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final String DEFAULT_SERVICE = "monitor-server.service";

    /** 重启动作可注入，便于单元测试与冒烟验证。 */
    @FunctionalInterface
    public interface Restarter {
        void restart() throws Exception;
    }

    /** 升级模块配置；字段语义与 Go 版 upgrade.Config 对应。 */
    public record Config(
            Path dir,
            Path binDir,
            Path webDir,
            Path agentBinDir,
            Path agentScriptPath,
            int backupKeep,
            boolean useSystemd,
            String service,
            String currentVersion,
            Path serverConfigPath,
            List<Path> extraConfigPaths) {
    }

    private final boolean enabled;
    private final Config cfg;
    private final Path incomingDir;
    private final Path unpackedDir;
    private final Path backupsDir;
    private final Path archiveDir;
    private final Path histPath;
    private final Path archivePath;
    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final Object lock = new Object();

    private UpgradeTask current;
    private List<UpgradeHistoryEntry> history = new ArrayList<>();
    private List<UpgradeArchiveEntry> archive = new ArrayList<>();
    private boolean applying;
    private Restarter restarter;

    private UpgradeManager() {
        this.enabled = false;
        this.cfg = null;
        this.incomingDir = null;
        this.unpackedDir = null;
        this.backupsDir = null;
        this.archiveDir = null;
        this.histPath = null;
        this.archivePath = null;
    }

    /** 未启用升级功能时使用：所有写操作返回「升级功能未启用」，读接口返回空。 */
    public static UpgradeManager disabled() {
        return new UpgradeManager();
    }

    public UpgradeManager(Config cfg) {
        if (cfg == null) {
            throw new UpgradeException("upgrade: 配置不能为空");
        }
        if (blank(cfg.dir()) || blank(cfg.binDir()) || blank(cfg.webDir()) || blank(cfg.agentBinDir())) {
            throw new UpgradeException("upgrade: 关键目录不能为空");
        }
        int keep = cfg.backupKeep() <= 0 ? 3 : cfg.backupKeep();
        String service = cfg.service() == null || cfg.service().isBlank()
                ? DEFAULT_SERVICE : cfg.service();
        List<Path> extra = cfg.extraConfigPaths() == null ? List.of() : List.copyOf(cfg.extraConfigPaths());
        this.cfg = new Config(cfg.dir(), cfg.binDir(), cfg.webDir(), cfg.agentBinDir(),
                cfg.agentScriptPath(), keep, cfg.useSystemd(), service,
                cfg.currentVersion() == null ? "" : cfg.currentVersion(),
                cfg.serverConfigPath(), extra);
        this.enabled = true;
        this.incomingDir = cfg.dir().resolve("incoming");
        this.unpackedDir = cfg.dir().resolve("unpacked");
        this.backupsDir = cfg.dir().resolve("backups");
        this.archiveDir = cfg.dir().resolve("archive");
        this.histPath = cfg.dir().resolve("history.json");
        this.archivePath = cfg.dir().resolve("archive.json");
        try {
            Files.createDirectories(incomingDir);
            Files.createDirectories(unpackedDir);
            Files.createDirectories(backupsDir);
            Files.createDirectories(archiveDir);
        } catch (IOException e) {
            throw new UpgradeException("创建升级目录失败: " + e.getMessage(), e);
        }
        pruneUnpacked(cfg.dir());
        loadHistory();
        loadArchive();
    }

    private static boolean blank(Path p) {
        return p == null || p.toString().isBlank();
    }

    public boolean isEnabled() {
        return enabled;
    }

    private void ensureEnabled() {
        if (!enabled) {
            throw new UpgradeException("升级功能未启用");
        }
    }

    public void setRestarter(Restarter restarter) {
        this.restarter = restarter;
    }

    /** 当前进程对应的 Go 架构标识（amd64 / arm64 / arm）。 */
    static String currentArch() {
        String arch = System.getProperty("os.arch", "").toLowerCase();
        return switch (arch) {
            case "amd64", "x86_64", "x64" -> "amd64";
            case "arm64", "aarch64" -> "arm64";
            case "arm" -> "arm";
            default -> arch;
        };
    }

    // ---- 上传 ----

    public UpgradeTask upload(byte[] data) {
        if (data == null) {
            throw new UpgradeException("未找到文件字段 'file'");
        }
        return upload(new ByteArrayInputStream(data));
    }

    /**
     * 解析上传的升级 tar.gz，解压并读取 manifest，返回 Task。
     * 同一时刻只保留一个待应用任务；上传新包会清理上一个待应用的 unpacked 目录。
     */
    public UpgradeTask upload(InputStream in) {
        ensureEnabled();
        if (in == null) {
            throw new UpgradeException("未找到文件字段 'file'");
        }
        String id = nextId();
        Path incoming = incomingDir.resolve(id + ".tar.gz");
        try {
            Files.createDirectories(incomingDir);
            try (InputStream src = in) {
                Files.copy(src, incoming, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            deleteQuietly(incoming);
            throw new UpgradeException("读取上传内容失败: " + e.getMessage(), e);
        }

        Path unpackDir = unpackedDir.resolve(id);
        try {
            Files.createDirectories(unpackDir);
            untarGz(incoming, unpackDir);
        } catch (UpgradeException e) {
            deleteTreeQuietly(unpackDir);
            deleteQuietly(incoming);
            throw new UpgradeException("解压失败: " + e.getMessage(), e);
        } catch (IOException e) {
            deleteTreeQuietly(unpackDir);
            deleteQuietly(incoming);
            throw new UpgradeException("解压失败: " + e.getMessage(), e);
        }

        try {
            Path manifestPath = unpackDir.resolve("manifest.json");
            if (!Files.isRegularFile(manifestPath)) {
                throw new UpgradeException("包内缺少 manifest.json");
            }
            UpgradeManifest mf;
            try {
                mf = mapper.readValue(Files.readAllBytes(manifestPath), UpgradeManifest.class);
            } catch (IOException e) {
                throw new UpgradeException("manifest.json 解析失败: " + e.getMessage(), e);
            }
            if (mf == null) {
                mf = new UpgradeManifest();
            }
            if (mf.version == null || mf.version.isEmpty()) {
                mf.version = "unknown";
            }
            if (mf.components == null) {
                mf.components = new ArrayList<>();
            }
            UpgradeVersion.validateVersionForUpload(cfg.currentVersion(), mf.version, mf.previousVersionMin);

            for (UpgradeComponent c : mf.components) {
                if (c == null) {
                    throw new UpgradeException("manifest component.source 不能为空");
                }
                Path src = safeComponentPath(unpackDir, c.source);
                if (!Files.exists(src)) {
                    throw new UpgradeException("manifest 声明的 " + c.source + " 不存在");
                }
                if (Files.isDirectory(src)) {
                    // 目录型组件（web，sync_dir）无法计算单文件 sha256，跳过
                    continue;
                }
                try {
                    c.checksum = "sha256:" + fileSha256(src);
                } catch (IOException e) {
                    throw new UpgradeException("计算 sha256 失败 " + c.source + ": " + e.getMessage(), e);
                }
            }

            UpgradeTask task = new UpgradeTask();
            task.id = id;
            task.version = mf.version;
            task.notes = mf.notes;
            task.previousVersionMin = mf.previousVersionMin;
            task.uploadedAt = System.currentTimeMillis();
            task.status = "pending";
            for (UpgradeComponent c : mf.components) {
                task.components.add(c.copy());
            }
            String arch = currentArch();
            for (UpgradeComponent c : task.components) {
                String name = c.name == null ? "" : c.name;
                switch (name) {
                    case "server" -> {
                        if (arch.equals(c.arch)) {
                            task.serverArch = c.arch;
                            try {
                                task.serverSize = pathSize(unpackDir.resolve(c.source));
                            } catch (IOException ignored) {
                                // 大小仅展示用
                            }
                        }
                    }
                    case "web" -> {
                        try {
                            task.webSize = pathSize(unpackDir.resolve(c.source));
                        } catch (IOException ignored) {
                            // 大小仅展示用
                        }
                    }
                    case "agent" -> {
                        if (c.arch != null && !c.arch.isEmpty()) {
                            task.agentArches.add(c.arch);
                        }
                    }
                    default -> {
                    }
                }
            }

            try {
                archivePackage(mf.version, incoming);
            } catch (RuntimeException e) {
                LOG.warn("归档升级包失败（不影响本次上传）: {}", e.getMessage());
            }
            deleteQuietly(incoming);

            synchronized (lock) {
                if (current != null && current.id != null && !current.id.isEmpty()) {
                    deleteTreeQuietly(unpackedDir.resolve(current.id));
                }
                current = task;
            }
            LOG.info("升级包已上传: id={}, version={}, agentArches={}", id, mf.version, task.agentArches);
            return task;
        } catch (UpgradeException e) {
            deleteTreeQuietly(unpackDir);
            deleteQuietly(incoming);
            throw e;
        }
    }

    // ---- 应用 ----

    /** 执行升级：基于当前待应用任务备份并替换组件后重启。 */
    public UpgradeTask apply(String operator) {
        ensureEnabled();
        String op = operator == null ? "" : operator;
        UpgradeTask t;
        Path unpackRoot;
        synchronized (lock) {
            t = current;
            if (t == null) {
                throw new UpgradeException("没有待应用的升级包，请先上传");
            }
            if ("applying".equals(t.status)) {
                throw new UpgradeException("升级正在进行中");
            }
            UpgradeVersion.validateVersionForUpload(cfg.currentVersion(), t.version, t.previousVersionMin);
            t.status = "applying";
            unpackRoot = unpackedDir.resolve(t.id);
        }
        try {
            UpgradeTask res = applyCore(t.id, t.version, t.components, unpackRoot, op, "apply");
            synchronized (lock) {
                if (current != null && t.id.equals(current.id)) {
                    current.status = res.status;
                    current.error = res.error;
                }
            }
            return res;
        } catch (UpgradeException e) {
            synchronized (lock) {
                if (current != null && t.id.equals(current.id)) {
                    current.status = e.task != null ? e.task.status : "failed";
                    current.error = e.task != null ? e.task.error : e.getMessage();
                }
            }
            throw e;
        }
    }

    /** 升级/回退的公共核心：备份当前 server/web/agent → 替换组件 → 重启 → 记录历史。 */
    private UpgradeTask applyCore(String id, String version, List<UpgradeComponent> components,
                                  Path unpackRoot, String operator, String action) {
        synchronized (lock) {
            if (applying) {
                UpgradeTask conflict = new UpgradeTask();
                conflict.id = id;
                conflict.version = version;
                conflict.status = "failed";
                conflict.components = copyComponents(components);
                conflict.error = "另一场升级/回退正在进行中";
                throw new UpgradeException("另一场升级/回退正在进行中，请稍后重试", conflict);
            }
            applying = true;
        }
        try {
            UpgradeTask t = new UpgradeTask();
            t.id = id;
            t.version = version;
            t.status = "applying";
            t.components = copyComponents(components);
            List<UpgradeComponent> comps = components == null ? List.of() : components;

            try {
                verifyComponents(unpackRoot, comps);
            } catch (UpgradeException e) {
                t.status = "failed";
                t.error = e.getMessage();
                recordHistory(id, version, action, operator, "failed", e.getMessage(), false);
                throw new UpgradeException(e.getMessage(), t);
            }
            fillMetadata(t, comps, unpackRoot);

            String ts = LocalDateTime.now().format(TS_FORMAT);
            Path backupDir = backupsDir.resolve(ts);
            try {
                Files.createDirectories(backupDir);
            } catch (IOException e) {
                t.status = "failed";
                t.error = e.getMessage();
                recordHistory(id, version, action, operator, "failed", e.getMessage(), false);
                throw new UpgradeException(e.getMessage(), t);
            }

            Path serverBin = cfg.binDir().resolve("monitor-server");
            boolean agentUpdated = false;
            boolean serverApplied = false;
            boolean webApplied = false;
            List<String> applyErrors = new ArrayList<>();

            // 0) 升级前备份配置文件
            try {
                backupConfigs(backupDir.resolve("configs"), version, applyErrors);
            } catch (IOException e) {
                applyErrors.add("备份配置文件失败: " + e.getMessage());
                LOG.warn("升级前配置文件备份失败: {}", e.getMessage());
            }

            // 1) 替换 server（仅当前架构）
            for (UpgradeComponent c : comps) {
                if (!"server".equals(c.name) || !currentArch().equals(c.arch)) {
                    continue;
                }
                if (Files.exists(serverBin)) {
                    try {
                        copyFileMode(serverBin, backupDir.resolve("monitor-server"), 0755);
                    } catch (IOException e) {
                        applyErrors.add("备份 server 失败: " + e.getMessage());
                    }
                }
                Path src = unpackRoot.resolve(c.source);
                int mode = componentMode(c, 0755);
                try {
                    replaceFileAtomic(src, serverBin, mode);
                    serverApplied = true;
                } catch (IOException e) {
                    applyErrors.add("替换 server 失败: " + e.getMessage());
                }
                break;
            }
            if (!serverApplied) {
                LOG.warn("升级包不包含当前架构 server 二进制: arch={}", currentArch());
            }

            // 2) 替换 web
            for (UpgradeComponent c : comps) {
                if (!"web".equals(c.name) || !"sync_dir".equals(c.action)) {
                    continue;
                }
                if (Files.exists(cfg.webDir())) {
                    try {
                        syncDir(cfg.webDir(), backupDir.resolve("web"));
                    } catch (IOException e) {
                        applyErrors.add("备份 web 失败: " + e.getMessage());
                    }
                }
                Path src = unpackRoot.resolve(c.source);
                try {
                    syncDirStaged(src, cfg.webDir());
                    webApplied = true;
                } catch (IOException e) {
                    applyErrors.add("替换 web 失败: " + e.getMessage());
                }
                break;
            }

            // 3) 新 agent 复制到自带 CDN；不主动推送主机升级
            for (UpgradeComponent c : comps) {
                if (!"agent".equals(c.name) || c.arch == null || c.arch.isEmpty()) {
                    continue;
                }
                Path destDir = cfg.agentBinDir().resolve("agent").resolve("linux").resolve(c.arch);
                try {
                    Files.createDirectories(destDir);
                } catch (IOException e) {
                    applyErrors.add("创建 agent 目录失败 " + destDir + ": " + e.getMessage());
                    continue;
                }
                Path dest = destDir.resolve("agent");
                if (Files.exists(dest)) {
                    try {
                        copyFile(dest, backupDir.resolve("agent-" + c.arch));
                    } catch (IOException ignored) {
                        // 备份失败不阻断替换；与 Go 版一致
                    }
                }
                Path src = unpackRoot.resolve(c.source);
                try {
                    replaceFileAtomic(src, dest, 0755);
                    agentUpdated = true;
                } catch (IOException e) {
                    applyErrors.add("复制 agent (" + c.arch + ") 失败: " + e.getMessage());
                }
            }

            // 3b) 新 agent-install.sh 复制到 AgentScriptPath
            if (cfg.agentScriptPath() != null && !cfg.agentScriptPath().toString().isBlank()) {
                for (UpgradeComponent c : comps) {
                    if (!"agent-script".equals(c.name)) {
                        continue;
                    }
                    if (Files.exists(cfg.agentScriptPath())) {
                        try {
                            copyFile(cfg.agentScriptPath(), backupDir.resolve("agent-install.sh"));
                        } catch (IOException ignored) {
                            // 备份失败不阻断替换
                        }
                    }
                    Path src = unpackRoot.resolve(c.source);
                    try {
                        replaceFileAtomic(src, cfg.agentScriptPath(), componentMode(c, 0755));
                        agentUpdated = true;
                    } catch (IOException e) {
                        applyErrors.add("复制 agent-install.sh 失败: " + e.getMessage());
                    }
                    break;
                }
            }

            // 任一组件替换失败时恢复本次已经替换的 server/web，避免留下混合版本
            if (!applyErrors.isEmpty()) {
                if (serverApplied) {
                    Path backup = backupDir.resolve("monitor-server");
                    if (Files.exists(backup)) {
                        try {
                            replaceFileAtomic(backup, serverBin, 0755);
                        } catch (IOException e) {
                            applyErrors.add("恢复 server 失败: " + e.getMessage());
                        }
                    } else {
                        deleteQuietly(serverBin);
                    }
                    serverApplied = false;
                }
                if (webApplied) {
                    Path backupWeb = backupDir.resolve("web");
                    if (Files.exists(backupWeb)) {
                        try {
                            syncDirStaged(backupWeb, cfg.webDir());
                        } catch (IOException e) {
                            applyErrors.add("恢复 web 失败: " + e.getMessage());
                        }
                    } else {
                        deleteTreeQuietly(cfg.webDir());
                    }
                    webApplied = false;
                }
            }

            pruneBackups();

            // 替换成功后解压目录即无用；失败时保留，便于直接重试应用
            if (applyErrors.isEmpty()) {
                deleteTreeQuietly(unpackRoot);
            }

            // 4) 重启 server（仅在确实替换了 server 二进制时）
            if (serverApplied && applyErrors.isEmpty()) {
                try {
                    restart();
                } catch (Exception e) {
                    applyErrors.add("重启 server 失败: " + e.getMessage());
                }
            }

            String result = applyErrors.isEmpty() ? "success" : "failed";
            String detail = String.join("; ", applyErrors);
            t.status = result;
            t.error = detail;
            recordHistory(id, version, action, operator, result, detail, agentUpdated);
            LOG.info("升级已应用: id={}, version={}, server={}, web={}, agent={}, result={}",
                    id, version, serverApplied, webApplied, agentUpdated, result);
            if ("failed".equals(result)) {
                throw new UpgradeException(detail, t);
            }
            return t;
        } finally {
            synchronized (lock) {
                applying = false;
            }
        }
    }

    private void fillMetadata(UpgradeTask t, List<UpgradeComponent> comps, Path unpackRoot) {
        String arch = currentArch();
        for (UpgradeComponent c : comps) {
            String name = c.name == null ? "" : c.name;
            switch (name) {
                case "server" -> {
                    if (arch.equals(c.arch)) {
                        t.serverArch = c.arch;
                        try {
                            t.serverSize = pathSize(unpackRoot.resolve(c.source));
                        } catch (IOException ignored) {
                            // 展示字段
                        }
                    }
                }
                case "web" -> {
                    try {
                        t.webSize = pathSize(unpackRoot.resolve(c.source));
                    } catch (IOException ignored) {
                        // 展示字段
                    }
                }
                case "agent" -> {
                    if (c.arch != null && !c.arch.isEmpty()) {
                        t.agentArches.add(c.arch);
                    }
                }
                default -> {
                }
            }
        }
    }

    // ---- 回退 ----

    /** 从归档中回退到指定版本：解压归档包后执行与升级相同的替换流程。 */
    public UpgradeTask rollbackTo(String version, String operator) {
        ensureEnabled();
        String v = version == null ? "" : version;
        synchronized (lock) {
            boolean found = false;
            for (UpgradeArchiveEntry e : archive) {
                if (v.equals(e.version)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                throw new UpgradeException("未找到版本 " + v + " 的归档包，无法回退");
            }
        }
        Path srcTar = archiveDir.resolve(sanitizeVersion(v) + ".tar.gz");
        if (!Files.exists(srcTar)) {
            throw new UpgradeException("版本 " + v + " 的归档包文件缺失");
        }
        String id = "rb-" + nextId();
        Path unpackDir = unpackedDir.resolve(id);
        try {
            Files.createDirectories(unpackDir);
        } catch (IOException e) {
            throw new UpgradeException(e.getMessage(), e);
        }
        try {
            try {
                untarGz(srcTar, unpackDir);
            } catch (UpgradeException e) {
                throw new UpgradeException("解压归档包失败: " + e.getMessage(), e);
            } catch (IOException e) {
                throw new UpgradeException("解压归档包失败: " + e.getMessage(), e);
            }
            Path manifestPath = unpackDir.resolve("manifest.json");
            if (!Files.isRegularFile(manifestPath)) {
                throw new UpgradeException("归档包缺少 manifest.json");
            }
            UpgradeManifest mf;
            try {
                mf = mapper.readValue(Files.readAllBytes(manifestPath), UpgradeManifest.class);
            } catch (IOException e) {
                throw new UpgradeException("归档包 manifest 解析失败: " + e.getMessage(), e);
            }
            if (mf == null) {
                mf = new UpgradeManifest();
            }
            if (mf.version == null || mf.version.isEmpty()) {
                mf.version = v;
            }
            if (mf.components == null) {
                mf.components = new ArrayList<>();
            }
            return applyCore(id, mf.version, mf.components, unpackDir,
                    operator == null ? "" : operator, "rollback_to");
        } finally {
            deleteTreeQuietly(unpackDir);
        }
    }

    // ---- 归档与历史 ----

    /** 已归档（已上传）的升级包列表，按上传时间倒序；仅返回归档文件仍存在的条目。 */
    public List<UpgradeArchiveEntry> archive() {
        synchronized (lock) {
            List<UpgradeArchiveEntry> out = new ArrayList<>();
            for (UpgradeArchiveEntry e : archive) {
                if (Files.exists(archiveDir.resolve(sanitizeVersion(e.version) + ".tar.gz"))) {
                    out.add(copyArchive(e));
                }
            }
            out.sort((a, b) -> Long.compare(b.uploadedAt, a.uploadedAt));
            return out;
        }
    }

    /** 删除指定版本的归档升级包（含归档记录）。 */
    public void deleteArchive(String version) {
        ensureEnabled();
        String v = version == null ? "" : version.trim();
        if (v.isEmpty()) {
            throw new UpgradeException("缺少版本号");
        }
        if (cfg.currentVersion() != null && !cfg.currentVersion().isEmpty()
                && v.equals(cfg.currentVersion())) {
            throw new UpgradeException("版本 " + v + " 正在运行，其升级包不能删除");
        }
        synchronized (lock) {
            int idx = -1;
            for (int i = 0; i < archive.size(); i++) {
                if (v.equals(archive.get(i).version)) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) {
                throw new UpgradeException("未找到版本 " + v + " 的升级包");
            }
            Path path = archiveDir.resolve(sanitizeVersion(v) + ".tar.gz");
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                throw new UpgradeException("删除升级包失败: " + e.getMessage(), e);
            }
            archive.remove(idx);
            saveArchiveLocked();
            LOG.info("升级包已删除: version={}", v);
        }
    }

    /** 把上传的原始 tar.gz 按版本归档，供随时回退；同版本重复上传则更新记录。 */
    void archivePackage(String version, Path srcTar) {
        String v = version == null ? "" : version;
        Path dst = archiveDir.resolve(sanitizeVersion(v) + ".tar.gz");
        try {
            copyFile(srcTar, dst);
        } catch (IOException e) {
            throw new UpgradeException("归档升级包失败: " + e.getMessage(), e);
        }
        long size;
        try {
            size = pathSize(dst);
        } catch (IOException e) {
            size = 0;
        }
        synchronized (lock) {
            boolean replaced = false;
            long now = System.currentTimeMillis();
            for (UpgradeArchiveEntry e : archive) {
                if (v.equals(e.version)) {
                    e.uploadedAt = now;
                    e.size = size;
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                UpgradeArchiveEntry e = new UpgradeArchiveEntry();
                e.id = randHex(8);
                e.version = v;
                e.uploadedAt = now;
                e.size = size;
                archive.add(e);
            }
            saveArchiveLocked();
        }
    }

    /** 当前待应用任务的快照（深拷贝）。 */
    public UpgradeTask current() {
        synchronized (lock) {
            return current == null ? null : current.copy();
        }
    }

    /** 历史记录（最新在前）。 */
    public List<UpgradeHistoryEntry> history() {
        synchronized (lock) {
            List<UpgradeHistoryEntry> out = new ArrayList<>();
            for (UpgradeHistoryEntry e : history) {
                out.add(copyHistory(e));
            }
            out.sort((a, b) -> Long.compare(b.at, a.at));
            return out;
        }
    }

    private void recordHistory(String id, String version, String action, String operator,
                               String result, String detail, boolean agentCDN) {
        UpgradeHistoryEntry entry = new UpgradeHistoryEntry();
        entry.id = id;
        entry.version = version;
        entry.action = action;
        entry.at = System.currentTimeMillis();
        entry.operator = operator;
        entry.result = result;
        entry.detail = detail;
        entry.agentCDNUpdated = agentCDN ? Boolean.TRUE : null;
        synchronized (lock) {
            history.add(entry);
            saveHistoryLocked();
        }
    }

    private void loadHistory() {
        if (!Files.exists(histPath)) {
            return;
        }
        try {
            List<UpgradeHistoryEntry> list = mapper.readValue(Files.readAllBytes(histPath),
                    new TypeReference<List<UpgradeHistoryEntry>>() {
                    });
            if (list != null) {
                history = new ArrayList<>(list);
            }
        } catch (IOException e) {
            LOG.warn("解析升级历史失败，将忽略: {}: {}", histPath, e.getMessage());
        }
    }

    private void saveHistoryLocked() {
        writeJsonAtomic(histPath, history);
    }

    private void saveArchiveLocked() {
        writeJsonAtomic(archivePath, archive);
    }

    private void loadArchive() {
        if (!Files.exists(archivePath)) {
            return;
        }
        try {
            List<UpgradeArchiveEntry> list = mapper.readValue(Files.readAllBytes(archivePath),
                    new TypeReference<List<UpgradeArchiveEntry>>() {
                    });
            if (list == null) {
                return;
            }
            List<UpgradeArchiveEntry> kept = new ArrayList<>();
            for (UpgradeArchiveEntry e : list) {
                if (e != null && e.version != null
                        && Files.exists(archiveDir.resolve(sanitizeVersion(e.version) + ".tar.gz"))) {
                    kept.add(e);
                }
            }
            archive = kept;
        } catch (IOException e) {
            LOG.warn("解析归档记录失败，将忽略: {}: {}", archivePath, e.getMessage());
        }
    }

    private void writeJsonAtomic(Path path, Object value) {
        try {
            byte[] data = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(value);
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.write(tmp, data);
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LOG.warn("写入升级记录失败: {}: {}", path, e.getMessage());
        }
    }

    // ---- 工具 ----

    private static void pruneUnpacked(Path dir) {
        Path root = dir.resolve("unpacked");
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> entries = Files.list(root)) {
            for (Path p : entries.toList()) {
                try {
                    deleteTree(p);
                } catch (IOException e) {
                    LOG.warn("清理升级解压残留失败: name={}, err={}", p.getFileName(), e.getMessage());
                }
            }
        } catch (IOException e) {
            LOG.warn("读取升级解压目录失败: {}", e.getMessage());
        }
    }

    static String sanitizeVersion(String v) {
        String s = v == null ? "" : v.trim();
        if (s.isEmpty()) {
            return "unknown";
        }
        return s.replace("/", "_").replace("\\", "_").replace(":", "_")
                .replace(" ", "_").replace("..", "_");
    }

    private void pruneBackups() {
        if (!Files.isDirectory(backupsDir)) {
            return;
        }
        try (Stream<Path> stream = Files.list(backupsDir)) {
            List<Path> backups = new ArrayList<>(stream.toList());
            if (backups.size() <= cfg.backupKeep()) {
                return;
            }
            backups.sort(Comparator.comparing(p -> p.getFileName().toString()));
            int remove = backups.size() - cfg.backupKeep();
            for (int i = 0; i < remove; i++) {
                deleteTreeQuietly(backups.get(i));
            }
        } catch (IOException e) {
            LOG.warn("裁剪升级备份失败: {}", e.getMessage());
        }
    }

    private void backupConfigs(Path dir, String version, List<String> applyErrors) throws IOException {
        List<Path> paths = new ArrayList<>();
        if (cfg.serverConfigPath() != null && !cfg.serverConfigPath().toString().isBlank()) {
            paths.add(cfg.serverConfigPath());
        }
        paths.addAll(cfg.extraConfigPaths());
        if (paths.isEmpty()) {
            return;
        }
        Files.createDirectories(dir);
        String ts = LocalDateTime.now().format(TS_FORMAT);
        for (Path p : paths) {
            if (p == null || p.toString().isBlank()) {
                continue;
            }
            if (!Files.exists(p) || Files.isDirectory(p)) {
                continue;
            }
            String base = p.getFileName().toString();
            Path dst = dir.resolve(base + "-v" + sanitizeVersion(version) + "-" + ts);
            try {
                copyFile(p, dst);
                LOG.info("升级前已备份配置文件: src={}, dst={}", p, dst);
            } catch (IOException e) {
                applyErrors.add("备份配置文件 " + p + " 失败: " + e.getMessage());
            }
        }
    }

    private void restart() throws Exception {
        if (restarter != null) {
            restarter.restart();
            return;
        }
        if (!cfg.useSystemd()) {
            throw new UpgradeException("非 systemd 模式暂不支持自动重启，请手动重启 monitor-server");
        }
        ProcessBuilder pb = new ProcessBuilder("systemctl", "restart", cfg.service());
        pb.inheritIO();
        Process p = pb.start();
        Thread waiter = new Thread(() -> {
            try {
                p.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "upgrade-restart-wait");
        waiter.setDaemon(true);
        waiter.start();
    }

    private static void untarGz(Path src, Path dst) throws IOException {
        String prefix = tarLeadingPrefix(src);
        Path cleanDst = dst.toAbsolutePath().normalize();
        try (InputStream fis = Files.newInputStream(src);
             GZIPInputStream gz = new GZIPInputStream(fis);
             TarArchiveInputStream tar = new TarArchiveInputStream(gz)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                String name = entry.getName();
                if (!prefix.isEmpty()) {
                    if (name.startsWith(prefix)) {
                        name = name.substring(prefix.length());
                    }
                    if (name.isEmpty()) {
                        continue;
                    }
                }
                Path target = cleanDst.resolve(name).normalize();
                if (!target.equals(cleanDst) && !target.startsWith(cleanDst)) {
                    throw new UpgradeException("非法路径: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else if (entry.isFile()) {
                    Path parent = target.getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    try (OutputStream out = Files.newOutputStream(target)) {
                        tar.transferTo(out);
                    }
                    setMode(target, entry.getMode());
                }
            }
        }
    }

    private static String tarLeadingPrefix(Path src) {
        try (InputStream fis = Files.newInputStream(src);
             GZIPInputStream gz = new GZIPInputStream(fis);
             TarArchiveInputStream tar = new TarArchiveInputStream(gz)) {
            String cand = "";
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                int slash = name.indexOf('/');
                String first = slash >= 0 ? name.substring(0, slash) : name;
                if (cand.isEmpty()) {
                    cand = first;
                } else if (!cand.equals(first)) {
                    return "";
                }
            }
            if (cand.isEmpty()) {
                return "";
            }
            return cand + "/";
        } catch (IOException e) {
            return "";
        }
    }

    private static void copyFile(Path src, Path dst) throws IOException {
        copyFileMode(src, dst, 0644);
    }

    private static void copyFileMode(Path src, Path dst, int mode) throws IOException {
        Path parent = dst.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (InputStream in = Files.newInputStream(src);
             OutputStream out = Files.newOutputStream(dst)) {
            in.transferTo(out);
        }
        setMode(dst, mode);
    }

    /** 同目录临时文件 + 原子 rename，避免直接覆盖正在运行的二进制。 */
    private static void replaceFileAtomic(Path src, Path dst, int mode) throws IOException {
        Path target = dst.toAbsolutePath();
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, ".upgrade-", "");
        try {
            try (InputStream in = Files.newInputStream(src);
                 OutputStream out = Files.newOutputStream(tmp)) {
                in.transferTo(out);
            }
            setMode(tmp, mode);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            deleteQuietly(tmp);
        }
    }

    private static void syncDir(Path src, Path dst) throws IOException {
        Files.createDirectories(dst);
        try (Stream<Path> existing = Files.list(dst)) {
            for (Path p : existing.toList()) {
                deleteTree(p);
            }
        }
        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(dst.resolve(src.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path target = dst.resolve(src.relativize(file));
                int mode = modeOf(file) & 0755;
                if (mode == 0) {
                    mode = 0644;
                }
                copyFileMode(file, target, mode);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** 先在目标目录同级完成完整同步，再切换目录名，避免复制中途失败把 web 目录清成半套。 */
    private static void syncDirStaged(Path src, Path dst) throws IOException {
        Path target = dst.toAbsolutePath();
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path stage = parent.resolve(".upgrade-web-" + randHex(8));
        try {
            syncDir(src, stage);
            Path old = parent.resolve(".upgrade-web-old-" + randHex(8));
            boolean hadOld = Files.exists(target);
            if (hadOld) {
                Files.move(target, old);
            }
            try {
                Files.move(stage, target);
            } catch (IOException e) {
                if (hadOld) {
                    try {
                        Files.move(old, target);
                    } catch (IOException ignored) {
                        // 恢复失败只能保留原错误
                    }
                }
                throw e;
            }
            if (hadOld) {
                deleteTreeQuietly(old);
            }
        } finally {
            deleteTreeQuietly(stage);
        }
    }

    private static String fileSha256(Path path) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(path)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long pathSize(Path path) throws IOException {
        if (!Files.isDirectory(path)) {
            return Files.size(path);
        }
        final long[] total = {0};
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                total[0] += attrs.size();
                return FileVisitResult.CONTINUE;
            }
        });
        return total[0];
    }

    private static int componentMode(UpgradeComponent c, int fallback) {
        if (c.mode == null || c.mode.isBlank()) {
            return fallback;
        }
        Integer parsed = parseOctal(c.mode);
        return parsed == null ? fallback : parsed;
    }

    private static Integer parseOctal(String s) {
        try {
            return Integer.parseInt(s.trim(), 8);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void setMode(Path path, int mode) {
        try {
            Set<PosixFilePermission> perms = EnumSet.noneOf(PosixFilePermission.class);
            if ((mode & 0400) != 0) perms.add(PosixFilePermission.OWNER_READ);
            if ((mode & 0200) != 0) perms.add(PosixFilePermission.OWNER_WRITE);
            if ((mode & 0100) != 0) perms.add(PosixFilePermission.OWNER_EXECUTE);
            if ((mode & 0040) != 0) perms.add(PosixFilePermission.GROUP_READ);
            if ((mode & 0020) != 0) perms.add(PosixFilePermission.GROUP_WRITE);
            if ((mode & 0010) != 0) perms.add(PosixFilePermission.GROUP_EXECUTE);
            if ((mode & 0004) != 0) perms.add(PosixFilePermission.OTHERS_READ);
            if ((mode & 0002) != 0) perms.add(PosixFilePermission.OTHERS_WRITE);
            if ((mode & 0001) != 0) perms.add(PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(path, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows 等非 POSIX 文件系统不支持权限位
        }
    }

    private static int modeOf(Path path) {
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(path);
            int mode = 0;
            if (perms.contains(PosixFilePermission.OWNER_READ)) mode |= 0400;
            if (perms.contains(PosixFilePermission.OWNER_WRITE)) mode |= 0200;
            if (perms.contains(PosixFilePermission.OWNER_EXECUTE)) mode |= 0100;
            if (perms.contains(PosixFilePermission.GROUP_READ)) mode |= 0040;
            if (perms.contains(PosixFilePermission.GROUP_WRITE)) mode |= 0020;
            if (perms.contains(PosixFilePermission.GROUP_EXECUTE)) mode |= 0010;
            if (perms.contains(PosixFilePermission.OTHERS_READ)) mode |= 0004;
            if (perms.contains(PosixFilePermission.OTHERS_WRITE)) mode |= 0002;
            if (perms.contains(PosixFilePermission.OTHERS_EXECUTE)) mode |= 0001;
            return mode;
        } catch (UnsupportedOperationException | IOException e) {
            return 0644;
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 清理失败不影响主流程
        }
    }

    private static void deleteTreeQuietly(Path path) {
        try {
            deleteTree(path);
        } catch (IOException ignored) {
            // 清理失败不影响主流程
        }
    }

    private static void deleteTree(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static String nextId() {
        return (System.nanoTime() & Long.MAX_VALUE) + "-" + randHex(4);
    }

    private static String randHex(int n) {
        byte[] bytes = new byte[n];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    static Path safeComponentPath(Path root, String source) {
        if (source == null || source.trim().isEmpty()) {
            throw new UpgradeException("manifest component.source 不能为空");
        }
        Path cleanRoot = root.toAbsolutePath().normalize();
        Path target = cleanRoot.resolve(source).normalize();
        if (!target.equals(cleanRoot) && !target.startsWith(cleanRoot)) {
            throw new UpgradeException("manifest 非法路径: " + source);
        }
        return target;
    }

    private static void verifyComponents(Path root, List<UpgradeComponent> components) {
        for (UpgradeComponent c : components) {
            if (c == null) {
                throw new UpgradeException("manifest component.source 不能为空");
            }
            Path src = safeComponentPath(root, c.source);
            if (!Files.exists(src)) {
                throw new UpgradeException("组件 " + c.source + " 不存在");
            }
            if (Files.isDirectory(src) || c.checksum == null || c.checksum.isEmpty()) {
                continue;
            }
            String want = c.checksum.startsWith("sha256:") ? c.checksum.substring("sha256:".length())
                    : c.checksum;
            if (want.length() != 64) {
                throw new UpgradeException("组件 " + c.source + " checksum 格式无效");
            }
            String got;
            try {
                got = fileSha256(src);
            } catch (IOException e) {
                throw new UpgradeException("校验组件 " + c.source + " 失败: " + e.getMessage(), e);
            }
            if (!got.equalsIgnoreCase(want)) {
                throw new UpgradeException("组件 " + c.source + " checksum 不匹配");
            }
        }
    }

    private static List<UpgradeComponent> copyComponents(List<UpgradeComponent> components) {
        List<UpgradeComponent> out = new ArrayList<>();
        if (components != null) {
            for (UpgradeComponent c : components) {
                if (c != null) {
                    out.add(c.copy());
                }
            }
        }
        return out;
    }

    private static UpgradeArchiveEntry copyArchive(UpgradeArchiveEntry e) {
        UpgradeArchiveEntry c = new UpgradeArchiveEntry();
        c.id = e.id;
        c.version = e.version;
        c.uploadedAt = e.uploadedAt;
        c.size = e.size;
        c.notes = e.notes;
        return c;
    }

    private static UpgradeHistoryEntry copyHistory(UpgradeHistoryEntry e) {
        UpgradeHistoryEntry c = new UpgradeHistoryEntry();
        c.id = e.id;
        c.version = e.version;
        c.action = e.action;
        c.at = e.at;
        c.operator = e.operator;
        c.result = e.result;
        c.detail = e.detail;
        c.agentCDNUpdated = e.agentCDNUpdated;
        return c;
    }
}
