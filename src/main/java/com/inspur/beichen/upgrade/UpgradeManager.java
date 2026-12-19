package com.inspur.beichen.upgrade;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.inspur.beichen.node.AgentUpgradeService;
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
 *
 * <p>工作目录布局（{@code upgrade.dir} 下）：</p>
 * <ul>
 *   <li>{@code incoming/}：上传过程中的临时 tar.gz；</li>
 *   <li>{@code unpacked/<taskId>/}：当前待应用任务的解压内容，启动时清空残留；</li>
 *   <li>{@code backups/<yyyyMMdd-HHmmss>/}：每次应用前的 server/web/agent/配置备份，按 backupKeep 裁剪；</li>
 *   <li>{@code archive/<sanitized-version>.tar.gz}：按版本归档的原始升级包，供回退使用；</li>
 *   <li>{@code history.json}、{@code archive.json}：历史与归档索引，原子写入。</li>
 * </ul>
 *
 * <p>线程安全：{@link #lock} 保护 current/history/archive 与 applying 标志；
 * 文件替换等耗时操作在锁外执行，通过 {@link #applying} 保证同一时刻只有一场升级或回退。</p>
 */
public class UpgradeManager {

    private static final Logger LOG = LoggerFactory.getLogger(UpgradeManager.class);
    /** 生成任务 ID、归档 ID 与临时目录随机后缀。 */
    private static final SecureRandom RANDOM = new SecureRandom();
    /** 备份目录与配置备份文件名使用的时间格式。 */
    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    /** 未配置 systemd 服务名时的默认值。 */
    private static final String DEFAULT_SERVICE = "monitor-server.service";

    /** 重启动作可注入，便于单元测试与冒烟验证。 */
    @FunctionalInterface
    public interface Restarter {
        void restart() throws Exception;
    }

    /**
     * 升级模块配置；字段语义与 Go 版 upgrade.Config 对应。
     *
     * @param dir               升级工作目录（incoming/unpacked/backups/archive 与索引文件）
     * @param binDir            server 二进制目录，应用时替换其下的 monitor-server
     * @param webDir            前端静态资源目录，web 组件按目录整体同步替换
     * @param agentBinDir       Agent CDN 根目录，agent 写入 {@code <agentBinDir>/agent/linux/<arch>/agent}
     * @param agentScriptPath   Agent 安装脚本目标路径
     * @param backupKeep        保留的备份目录份数（&lt;=0 时按 3 处理）
     * @param useSystemd        是否允许通过 systemctl 重启服务
     * @param service           systemd 服务名
     * @param currentVersion    当前运行版本，用于上传/应用时的版本比较
     * @param serverConfigPath  升级前需要备份的 application.yml 路径
     * @param extraConfigPaths  额外需要备份的配置文件路径
     */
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

    /** 是否启用升级功能；disabled 实例为 false。 */
    private final boolean enabled;
    /** 规范化后的配置；disabled 实例为 null。 */
    private final Config cfg;
    /** 上传临时包目录 {@code <dir>/incoming}。 */
    private final Path incomingDir;
    /** 解压工作目录 {@code <dir>/unpacked}。 */
    private final Path unpackedDir;
    /** 应用前备份目录 {@code <dir>/backups}。 */
    private final Path backupsDir;
    /** 归档包目录 {@code <dir>/archive}。 */
    private final Path archiveDir;
    /** 升级历史索引文件 {@code history.json}。 */
    private final Path histPath;
    /** 归档索引文件 {@code archive.json}。 */
    private final Path archivePath;
    /** manifest 与索引 JSON 编解码；忽略未知字段以兼容前后版本。 */
    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    /** 保护 current/history/archive/applying 的锁；文件 I/O 不在此锁内执行。 */
    private final Object lock = new Object();

    /** 当前待应用或最近一次应用的任务；同一时刻只保留一个。 */
    private UpgradeTask current;
    /** 升级历史记录，持久化到 history.json。 */
    private List<UpgradeHistoryEntry> history = new ArrayList<>();
    /** 归档索引记录，持久化到 archive.json。 */
    private List<UpgradeArchiveEntry> archive = new ArrayList<>();
    /** 是否有升级/回退正在执行，防止并发替换组件。 */
    private boolean applying;
    /** 可注入的重启实现；为空时按 systemd 配置执行。 */
    private Restarter restarter;

    /** 构造禁用实例：不创建任何目录，所有写操作抛「升级功能未启用」。 */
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

    /**
     * 按配置初始化升级管理器：校验关键目录、填充默认值、创建工作目录并加载索引。
     *
     * <p>启动时清空 unpacked 残留：上次进程退出后待应用任务的解压目录已无对应内存状态，
     * 保留只会占用磁盘。历史/归档索引解析失败仅告警并忽略，不阻断服务启动。</p>
     */
    public UpgradeManager(Config cfg) {
        if (cfg == null) {
            throw new UpgradeException("upgrade: 配置不能为空");
        }
        if (blank(cfg.dir()) || blank(cfg.binDir()) || blank(cfg.webDir()) || blank(cfg.agentBinDir())) {
            throw new UpgradeException("upgrade: 关键目录不能为空");
        }
        // 归一化默认值：备份保留数非法时回退 3，服务名留空时用 monitor-server.service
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

    /** 判断路径为空或仅含空白。 */
    private static boolean blank(Path p) {
        return p == null || p.toString().isBlank();
    }

    /** 升级功能是否启用。 */
    public boolean isEnabled() {
        return enabled;
    }

    /** 写操作入口统一检查启用状态。 */
    private void ensureEnabled() {
        if (!enabled) {
            throw new UpgradeException("升级功能未启用");
        }
    }

    /** 替换默认 systemd 重启实现；传入 null 可恢复默认行为。 */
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

    /** 上传升级包（内存字节形式），便于测试直接构造 tar.gz。 */
    public UpgradeTask upload(byte[] data) {
        if (data == null) {
            throw new UpgradeException("未找到文件字段 'file'");
        }
        return upload(new ByteArrayInputStream(data));
    }

    /**
     * 解析上传的升级 tar.gz，解压并读取 manifest，返回 Task。
     * 同一时刻只保留一个待应用任务；上传新包会清理上一个待应用的 unpacked 目录。
     *
     * <p>流程：先把上传流落到 incoming 临时文件 → 解压到 unpacked/&lt;id&gt;（失败即清理）→
     * 读取并校验 manifest 与组件路径/摘要 → 构造任务与展示元数据 → 尽力归档原始包 →
     * 加锁替换 current 并删除上一个 pending 任务的解包目录。任何失败都会清理本次临时产物，
     * 不会影响已经存在的 current。</p>
     */
    public UpgradeTask upload(InputStream in) {
        ensureEnabled();
        if (in == null) {
            throw new UpgradeException("未找到文件字段 'file'");
        }
        // 生成唯一任务 ID，并把上传流保存为 incoming 临时包，后续解压与归档都基于该文件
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

        // 解压到独立目录，避免半成品覆盖旧任务；解压自带 zip-slip 校验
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
            // 与 Go 版一致：缺 version 时按 unknown 记录，再交给版本校验拦截
            if (mf.version == null || mf.version.isEmpty()) {
                mf.version = "unknown";
            }
            if (mf.components == null) {
                mf.components = new ArrayList<>();
            }
            UpgradeVersion.validateVersionForUpload(cfg.currentVersion(), mf.version, mf.previousVersionMin);

            // 校验每个组件路径不越界、包内确实存在；单文件组件重新计算 sha256 覆盖 manifest 声明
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

            // 组装返回给前端的任务快照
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
            // 填充展示字段：仅当前架构的 server 计入 serverArch/serverSize，agent 记录所有架构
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

            // 归档失败只告警：不因历史版本留存失败而阻断本次上传
            try {
                archivePackage(mf.version, incoming);
            } catch (RuntimeException e) {
                LOG.warn("归档升级包失败（不影响本次上传）: {}", e.getMessage());
            }
            deleteQuietly(incoming);

            // 替换 current，并清理上一个待应用任务的解压目录（其包已不可再应用）
            synchronized (lock) {
                if (current != null && current.id != null && !current.id.isEmpty()) {
                    deleteTreeQuietly(unpackedDir.resolve(current.id));
                }
                current = task;
            }
            LOG.info("升级包已上传: id={}, version={}, agentArches={}", id, mf.version, task.agentArches);
            return task;
        } catch (UpgradeException e) {
            // 任一校验失败都清理本次解压与临时包，保留原有 current 不受影响
            deleteTreeQuietly(unpackDir);
            deleteQuietly(incoming);
            throw e;
        }
    }

    // ---- 应用 ----

    /**
     * 执行升级：基于当前待应用任务备份并替换组件后重启。
     *
     * <p>入口处校验待应用任务与版本，并把状态置为 applying；失败时把错误写回 current，
     * 成功时写回 success。具体替换逻辑复用 {@link #applyCore}。</p>
     */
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
            // 应用前再次校验：上传后当前版本可能已变化，避免重复应用或降级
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

    /**
     * 升级/回退的公共核心：备份当前 server/web/agent → 替换组件 → 重启 → 记录历史。
     *
     * <p>并发控制：用 {@code applying} 标志保证同一时刻只有一场升级或回退，冲突时抛出
     * 带失败任务的 {@link UpgradeException}，由控制器返回 500 {@code {task,error}}。</p>
     *
     * <p>失败处理：组件校验/备份目录创建失败直接记失败历史并抛出；替换阶段的错误收集到
     * applyErrors，任一组件失败时恢复本次已替换的 server/web（有备份则还原，无备份则删除），
     * agent/脚本/CDN 文件不参与回滚（与 Go 版一致，重试即可覆盖）；只有 server 真正替换成功
     * 且无任何错误时才调用重启，避免未替换 server 时误重启。</p>
     *
     * <p>解压目录清理：成功时删除 unpackRoot；失败时保留，便于修复后直接重试 apply。</p>
     */
    private UpgradeTask applyCore(String id, String version, List<UpgradeComponent> components,
                                  Path unpackRoot, String operator, String action) {
        // 互斥门禁：同一时刻只允许一场升级/回退，冲突立即返回可诊断失败任务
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

            // 应用前再次校验包内组件存在性与 sha256，防止解压后文件被篡改或损坏
            try {
                verifyComponents(unpackRoot, comps);
            } catch (UpgradeException e) {
                t.status = "failed";
                t.error = e.getMessage();
                recordHistory(id, version, action, operator, "failed", e.getMessage(), false);
                throw new UpgradeException(e.getMessage(), t);
            }
            fillMetadata(t, comps, unpackRoot);

            // 每次应用使用独立时间戳备份目录，后续按 backupKeep 裁剪最旧目录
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

            // 目标位置按配置固定：server 二进制、web 目录、agent CDN 根与安装脚本路径
            Path serverBin = cfg.binDir().resolve("monitor-server");
            boolean agentUpdated = false;
            boolean serverApplied = false;
            boolean webApplied = false;
            List<String> applyErrors = new ArrayList<>();

            // 0) 升级前备份配置文件（application.yml 与额外配置），备份失败记入错误但不中断后续替换
            try {
                backupConfigs(backupDir.resolve("configs"), version, applyErrors);
            } catch (IOException e) {
                applyErrors.add("备份配置文件失败: " + e.getMessage());
                LOG.warn("升级前配置文件备份失败: {}", e.getMessage());
            }

            // 1) 替换 server（仅当前架构）：先备份旧文件，再同目录临时文件原子替换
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

            // 2) 替换 web：仅处理 action=sync_dir 的目录组件，先备份旧目录再原子切换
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

            // 3) 新 agent 复制到自带 CDN；不主动推送主机升级（由 Agent 升级接口按需下发）
            String agentVersion = null;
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
                    // 组件级版本优先，缺省沿用升级包版本，写入 CDN 版本标记供主机列表比较
                    String v = c.version == null || c.version.isBlank() ? version : c.version.trim();
                    if (v != null && !v.isBlank()) {
                        agentVersion = v;
                    }
                } catch (IOException e) {
                    applyErrors.add("复制 agent (" + c.arch + ") 失败: " + e.getMessage());
                }
            }
            if (agentVersion != null) {
                try {
                    AgentUpgradeService.writeLatestVersion(cfg.agentBinDir(), agentVersion);
                } catch (IOException e) {
                    applyErrors.add("写入 Agent 版本标记失败: " + e.getMessage());
                }
            }

            // 3b) 新 agent-install.sh 复制到 AgentScriptPath（配置为空时跳过）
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

            // 任一组件替换失败时恢复本次已经替换的 server/web，避免留下混合版本；
            // 备份存在则还原，原本不存在则删除新文件。agent 与脚本不回滚。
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

            // 备份目录只保留最近 backupKeep 份（按时间戳名称排序，删除最旧）
            pruneBackups();

            // 替换成功后解压目录即无用；失败时保留，便于直接重试应用
            if (applyErrors.isEmpty()) {
                deleteTreeQuietly(unpackRoot);
            }

            // 4) 重启 server（仅在确实替换了 server 二进制且此前无错误时）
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
            // 无论成功或失败都释放互斥标志，避免后续升级被永久阻塞
            synchronized (lock) {
                applying = false;
            }
        }
    }

    /**
     * 填充应用/回退返回任务的展示字段：当前架构 server 的架构与大小、web 大小、agent 架构列表。
     * 读取失败不影响应用流程，仅保持默认 0/空值。
     */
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

    /**
     * 从归档中回退到指定版本：解压归档包后执行与升级相同的替换流程。
     *
     * <p>先在归档索引中确认版本存在，再检查归档 tar.gz 文件；临时解压到
     * {@code unpacked/rb-<id>}，读取 manifest 后复用 {@link #applyCore}（action=rollback_to），
     * 结束后无论成败都删除临时解压目录。</p>
     */
    public UpgradeTask rollbackTo(String version, String operator) {
        ensureEnabled();
        String v = version == null ? "" : version;
        // 归档索引校验：未归档版本不能回退（与 Go 版错误文案一致）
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
        // 索引存在但文件被手工删除时给出明确提示，而不是解压报错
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
            // 归档包缺版本字段时用请求的版本号兜底，保证历史记录可读
            if (mf.version == null || mf.version.isEmpty()) {
                mf.version = v;
            }
            if (mf.components == null) {
                mf.components = new ArrayList<>();
            }
            return applyCore(id, mf.version, mf.components, unpackDir,
                    operator == null ? "" : operator, "rollback_to");
        } finally {
            // 回退用的临时解压目录不保留（applyCore 成功时也会删，失败时这里兜底）
            deleteTreeQuietly(unpackDir);
        }
    }

    // ---- 归档与历史 ----

    /** 已归档（已上传）的升级包列表，按上传时间倒序；仅返回归档文件仍存在的条目。 */
    public List<UpgradeArchiveEntry> archive() {
        synchronized (lock) {
            List<UpgradeArchiveEntry> out = new ArrayList<>();
            // 过滤文件已丢失的索引记录，避免前端展示无法回退的版本
            for (UpgradeArchiveEntry e : archive) {
                if (Files.exists(archiveDir.resolve(sanitizeVersion(e.version) + ".tar.gz"))) {
                    out.add(copyArchive(e));
                }
            }
            out.sort((a, b) -> Long.compare(b.uploadedAt, a.uploadedAt));
            return out;
        }
    }

    /**
     * 删除指定版本的归档升级包（含归档记录）。
     *
     * <p>禁止删除正在运行的当前版本；版本为空或不存在时抛出可展示错误。</p>
     */
    public void deleteArchive(String version) {
        ensureEnabled();
        String v = version == null ? "" : version.trim();
        if (v.isEmpty()) {
            throw new UpgradeException("缺少版本号");
        }
        // 当前运行版本的归档包是回退兜底，禁止删除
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
        // 文件名使用 sanitizeVersion 处理，防止版本号中的路径分隔符逃出 archive 目录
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
            // 同版本重复上传覆盖归档文件并刷新时间/大小，不新增重复条目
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

    /** 追加一条升级历史并立即持久化；agentCDN 为 false 时字段留空不序列化。 */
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

    /** 加载升级历史索引；文件缺失或损坏时忽略（损坏告警），不影响服务启动。 */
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

    /** 持久化历史索引；调用方必须持有 {@link #lock}。 */
    private void saveHistoryLocked() {
        writeJsonAtomic(histPath, history);
    }

    /** 持久化归档索引；调用方必须持有 {@link #lock}。 */
    private void saveArchiveLocked() {
        writeJsonAtomic(archivePath, archive);
    }

    /**
     * 加载归档索引，并过滤掉归档 tar.gz 已不存在的条目（例如被手工清理），
     * 避免回退接口选中后才发现文件缺失。
     */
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

    /** 写 JSON 到临时文件再原子替换目标，避免进程中断留下半截索引；写失败仅告警。 */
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
                // 某些文件系统不支持 ATOMIC_MOVE，退化为普通覆盖移动
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LOG.warn("写入升级记录失败: {}: {}", path, e.getMessage());
        }
    }

    // ---- 工具 ----

    /** 启动时清理 unpacked 目录下的所有残留（上次进程退出后已无对应内存任务）。 */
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

    /**
     * 把版本号转成安全文件名片段：去除首尾空白，空值记为 unknown，
     * 并把路径分隔符、冒号、空格与 ".." 替换为下划线，防止归档文件逃出目录。
     */
    static String sanitizeVersion(String v) {
        String s = v == null ? "" : v.trim();
        if (s.isEmpty()) {
            return "unknown";
        }
        return s.replace("/", "_").replace("\\", "_").replace(":", "_")
                .replace(" ", "_").replace("..", "_");
    }

    /** 按备份目录名（时间戳）排序，只保留最近 backupKeep 份，删除最旧目录。 */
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

    /**
     * 备份 application.yml 与额外配置文件到本次备份目录，文件名附加目标版本与时间戳。
     * 单个配置备份失败写入 applyErrors（触发应用失败与回滚），不直接抛出。
     */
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

    /**
     * 重启 Server：优先使用注入的 Restarter；未注入且非 systemd 模式直接报错；
     * systemd 模式异步启动 {@code systemctl restart <service>}，不阻塞当前请求等待结果。
     */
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
        // 守护线程等待 systemctl 退出，仅用于回收子进程，不阻塞接口响应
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

    /**
     * 解压 tar.gz 到目标目录。
     *
     * <p>安全措施：先用 {@link #tarLeadingPrefix} 判断是否所有文件都在唯一顶层目录下，
     * 是则剥离该前缀；每个条目的目标路径都 normalize 后校验必须仍在目标目录内（zip-slip 防护）。
     * 目录条目创建目录，文件条目创建父目录、写出内容并尽量恢复 POSIX 权限位。</p>
     */
    private static void untarGz(Path src, Path dst) throws IOException {
        String prefix = tarLeadingPrefix(src);
        Path cleanDst = dst.toAbsolutePath().normalize();
        try (InputStream fis = Files.newInputStream(src);
             GZIPInputStream gz = new GZIPInputStream(fis);
             TarArchiveInputStream tar = new TarArchiveInputStream(gz)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                String name = entry.getName();
                // 包内所有文件共享同一顶层目录时剥离，支持 tar -czf pkg.tar.gz pkg/ 的常见打包方式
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

    /**
     * 判断 tar.gz 内所有文件是否共享同一个顶层目录，是则返回 "目录名/" 作为待剥离前缀；
     * 若存在多个顶层条目、没有文件或读取失败，返回空串表示按原路径解压。
     */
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

    /** 复制普通文件并设置默认权限 0644。 */
    private static void copyFile(Path src, Path dst) throws IOException {
        copyFileMode(src, dst, 0644);
    }

    /** 复制文件并设置指定 POSIX 权限位（非 POSIX 文件系统忽略权限设置）。 */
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
        // 临时文件必须与目标同目录，才能保证同一文件系统上的原子重命名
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
                // 文件系统不支持原子移动时退化为普通覆盖
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            deleteQuietly(tmp);
        }
    }

    /**
     * 用源目录完整替换目标目录：先清空目标目录，再递归复制源目录内容。
     * 文件权限只保留执行位（&amp; 0755），全无权限时回退 0644。
     */
    private static void syncDir(Path src, Path dst) throws IOException {
        Files.createDirectories(dst);
        try (Stream<Path> existing = Files.list(dst)) {
            for (Path p : existing.toList()) {
                deleteTree(p);
            }
        }
        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            /** 进入源目录时在目标目录创建对应子目录。 */
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(dst.resolve(src.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }

            /** 复制文件并保留执行位权限。 */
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
        // 同级 staging 目录：同步完成后再 rename 切换，失败时原目录不受影响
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
                // 切换失败时把旧目录挪回原位，保留原始错误继续上抛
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

    /** 计算文件 SHA-256，返回 64 位小写十六进制（不含 "sha256:" 前缀）。 */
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

    /** 计算文件或目录的总字节数；目录递归累加所有文件大小，用于任务展示。 */
    private static long pathSize(Path path) throws IOException {
        if (!Files.isDirectory(path)) {
            return Files.size(path);
        }
        final long[] total = {0};
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            /** 累加每个文件的大小。 */
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                total[0] += attrs.size();
                return FileVisitResult.CONTINUE;
            }
        });
        return total[0];
    }

    /** 解析组件声明的八进制权限；未声明或非法时使用 fallback。 */
    private static int componentMode(UpgradeComponent c, int fallback) {
        if (c.mode == null || c.mode.isBlank()) {
            return fallback;
        }
        Integer parsed = parseOctal(c.mode);
        return parsed == null ? fallback : parsed;
    }

    /** 按八进制解析权限字符串，非法返回 null。 */
    private static Integer parseOctal(String s) {
        try {
            return Integer.parseInt(s.trim(), 8);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 把数字权限位转换为 POSIX 权限集合并设置；非 POSIX 文件系统（如 Windows）静默忽略。 */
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

    /** 读取 POSIX 权限位并转为数字；不支持或读取失败时返回 0644。 */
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

    /** 删除单个文件/空目录，失败忽略（用于清理临时文件）。 */
    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 清理失败不影响主流程
        }
    }

    /** 递归删除目录树，失败忽略（用于清理解压/备份残留）。 */
    private static void deleteTreeQuietly(Path path) {
        try {
            deleteTree(path);
        } catch (IOException ignored) {
            // 清理失败不影响主流程
        }
    }

    /** 递归删除目录树；路径不存在时直接返回，删除文件后按后序删除目录。 */
    private static void deleteTree(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            /** 先删除目录下的文件。 */
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            /** 子项删除后再删除目录本身（后序删除）。 */
            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** 生成任务/临时目录 ID：时间戳（纳秒取正）+ 8 位随机十六进制，避免同毫秒冲突。 */
    private static String nextId() {
        return (System.nanoTime() & Long.MAX_VALUE) + "-" + randHex(4);
    }

    /** 生成 n 字节随机数的十六进制字符串（长度 2n）。 */
    private static String randHex(int n) {
        byte[] bytes = new byte[n];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * 把 manifest 中的组件相对路径解析到解压根目录下，并拒绝空路径与路径穿越
     * （解析后必须仍在根目录内）。
     */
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

    /**
     * 应用前校验组件：路径安全、文件存在；单文件组件若带 checksum，则要求 64 位十六进制
     * 并重新计算 sha256 比对（忽略大小写）。目录组件跳过摘要校验。
     */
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

    /** 深拷贝组件列表，过滤 null 元素，供失败任务快照使用。 */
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

    /** 复制归档记录，避免接口返回后调用方修改内部列表元素。 */
    private static UpgradeArchiveEntry copyArchive(UpgradeArchiveEntry e) {
        UpgradeArchiveEntry c = new UpgradeArchiveEntry();
        c.id = e.id;
        c.version = e.version;
        c.uploadedAt = e.uploadedAt;
        c.size = e.size;
        c.notes = e.notes;
        return c;
    }

    /** 复制历史记录，避免接口返回后调用方修改内部列表元素。 */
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
