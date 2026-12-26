# 北辰 Server

<div align="center">

**北辰运维平台的服务端**：基于 Spring Boot 3（JDK 21）的无状态中心服务。接收 Agent 上报的指标、日志与安全数据，写入时序库 / 日志后端，并把配置、协作与审计状态存入关系库；同时向前端提供 REST / WebSocket 接口，承担告警评估、巡检、拨测、审批、AI 辅助运维等能力。

</div>

> **相关工程**：[前端 beichen-web](../beichen-web) · [Agent beichen-agent](../beichen-agent)
> **验收记录**：[首轮验证验收](docs/acceptance/2026-12-13-phase1.md)

## 定位

北辰 Server 是北辰运维平台的服务端（Spring Boot 3 + MyBatis + MySQL 状态库），配置统一使用 Spring Boot 的 `application.yml`，不兼容英招 Go 版配置格式。

- **无状态**：配置、用户、规则、资产、审计、审批、AI 设置等状态全部存关系库；指标存时序库；日志存 VictoriaLogs。重启不丢数据，三者均可与 Server 分机部署。
- **硬依赖**：关系库（当前支持 MySQL 8+）与时序库（当前默认 VictoriaMetrics）为必选依赖，启动前必须配置。
- **前后端分离**：生产环境由本服务托管前端构建产物（`webDir`），开发态前端独立运行并代理到本服务。
- **Agent 独立发版**：Server 与 Agent 不再共用版本号，Agent 版本以 CDN 标记 `<agentBinDir>/agent/VERSION` 为准。

## 架构

```
Agent(beichen-agent) --HTTP 上报/领取指令--> beichen-server(Spring Boot / JAR + systemd)
                                                |
                                                |-- 状态读写 --> MySQL 状态库（硬依赖）
                                                |-- remote_write / PromQL --> 时序库（VictoriaMetrics）
                                                |-- 日志写入 / 检索 --> VictoriaLogs
                                                |-- REST / WebSocket --> Web 前端（Vue 3）
                                                |-- 告警引擎 --> 邮件 / Webhook / 钉钉 / 飞书 / 企业微信
                                                |-- AI（可选） --> OpenAI 兼容模型端点
```

## 特性

- **主机与指标**：Agent 上报解码、节点注册与在线状态、指标补全（含 Nginx 访问派生指标）、Prometheus `remote_write` 写入、即时/区间查询、实时指标 WebSocket、指标目录与历史导出。
- **集中日志**：日志上报（体积上限、限速、鉴权与来源校验）写入 VictoriaLogs，支持字段检索、游标分页、字段目录、日志规则模板与日志资产映射（`assets` / `podAssets`）。
- **告警**：阈值、主机离线、服务离线、主从切换、集群故障、PromQL 六类规则；支持持续时长、实例维度、周期静默、维护窗口、告警升级与重复提醒、抑制、分组与收敛；邮件 / Webhook / 钉钉 / 飞书 / 企业微信五类通知渠道；认领、指派、评论、关闭、重开等协作处置；重启后恢复活跃状态；告警下钻（影响面与关系邻域）。
- **资产台账**：主机 / 中间件 / 容器 / 服务端点自动建档，采集值与人工值分离，字段级变更历史，关系边（`runs_on` / `member_of` / `depends_on` / `exposes`）与多跳拓扑；资产类型、标签、忽略、归档恢复与导出。
- **中间件与容器**：15 类中间件视图与配置；Docker 管理面（端点、容器、镜像、日志与启停/重启/删除，Server 直连 daemon）；Kubernetes 管理面（集群聚合、工作负载 / Pod / 事件 / 对象 / 日志查询，重启、扩缩容、删除 Pod，`k8s-live.yaml` 直连 apiserver），对象详情按白名单投影。
- **配置巡检**：L2 前后快照 diff、L3 与标杆资产比对，只给结论不自动修复；支持周期调度、立即执行、差异项与快照查询。
- **服务拨测与状态页**：HTTP / HTTPS / TCP / ICMP 拨测，证书到期预警，故障与恢复告警对账，免登录对外状态页（`/api/v1/status`）。
- **安全监测与入侵防御**：安全摘要、事件、基线、合规矩阵 CSV 导出、护栏风险与高危命令事后发现；防御任务下发与能力协商、回执状态流转。
- **Ops 下行操作**：参数化动作目录、任务状态机、批量与取消、能力协商；只读动作、`svc.restart` 写动作、`file.push` 文件分发（上传、引用、领取注入）；危险参数规则与写动作审批门禁。
- **审批（高风险操作双人复核）**：可配置的审批入口、不可自批、批准人需具备底层权限、批准即执行；覆盖 Ops 写操作、Agent 升级、Docker / K8s 写操作、Server 升级等。
- **RBAC 与审计**：多用户、角色与权限目录、资源范围（节点分组 + 业务标签）；Cookie 会话认证；链式 HMAC 审计、完整性校验、导出与按人/时间/路径过滤。
- **系统自监控与数据保留**：自身运行状态接口、告警处置记录 / 巡检报告 / 审计事件保留策略与立即清理。
- **仪表盘与界面设置**：自定义仪表盘持久化、大屏配置、界面品牌设置、值班台、Nginx 访问分析与 IP 地理库（ip2region）。
- **报告与升级**：巡检报告（日/周/月报）HTML 生成与历史管理；Agent 安装脚本与二进制分发（`/install/agent-install.sh`、`/bin/**`）；Agent 在线升级（单节点/批量、审批门禁、上报响应下发指令）；Server 自身升级包校验、备份、回滚与历史记录。
- **AI 辅助运维（默认关闭）**：OpenAI 兼容端点，只读运维诊断、健康概览统计（主机 / 告警 / 拨测）与运维问答，配置与 API Key 存状态库、Key 只写不读。

## 技术栈

| 类别 | 选型 |
|---|---|
| 运行时 | JDK 21 |
| 框架 | Spring Boot 3.2.3（Web、WebSocket、Actuator、Mail） |
| 持久层 | MyBatis 3.0.3 + MySQL Connector/J（测试用 H2） |
| 时序 / 日志 | Prometheus remote_write 协议、VictoriaMetrics、VictoriaLogs |
| 编解码 | Protobuf 3.25.1、Snappy 0.4、BouncyCastle 1.78、commons-compress 1.26.1 |
| 其他 | ip2region 2.6.5（IP 地理库）、Jackson YAML |
| 构建 | Maven 3.9+（可离线 `-o`） |

## 目录结构

```
beichen-server/
├── pom.xml                     # Maven 构建与依赖
├── scripts/smoke.sh            # 首轮冒烟脚本
├── docs/acceptance/            # 实机验收记录
└── src/
    ├── main/java/com/inspur/beichen/
    │   ├── ai/                 # AI 助手（配置、上下文、模型调用）
    │   ├── alert/              # 告警规则、评估、通知、协作、分组、抑制、维护
    │   ├── api/                # 节点、指标查询与导出
    │   ├── approval/           # 高风险操作审批
    │   ├── asset/              # 资产台账、变更、关系与拓扑
    │   ├── audit/              # 审计事件与完整性校验
    │   ├── auth/               # 登录、会话、RBAC 与资源范围
    │   ├── config/             # application.yml 配置绑定、状态库初始化与校验
    │   ├── container/          # Docker / Kubernetes 管理面
    │   ├── dashboard/          # 自定义仪表盘
    │   ├── dial/               # 服务拨测与对外状态页
    │   ├── host/               # 主机、分组、中间件与代理状态
    │   ├── ingest/             # Agent 上报接入
    │   ├── inspect/            # 配置巡检与调度
    │   ├── log/                # 日志接入与查询（VictoriaLogs）
    │   ├── metrics/            # 指标目录
    │   ├── nginxaccess/        # Nginx 访问分析与地理分布
    │   ├── node/               # 节点注册与 Agent 升级
    │   ├── ops/                # 下行操作任务与文件分发
    │   ├── report/             # 巡检报告生成与历史
    │   ├── retention/          # 数据保留策略与清理
    │   ├── screen/             # 数据大屏配置
    │   ├── security/           # 安全监测与入侵防御
    │   ├── selfmon/            # 自身运行状态
    │   ├── ui/                 # 界面设置
    │   ├── upgrade/            # Server 自身升级
    │   ├── web/                # 健康检查、版本、安装分发、静态资源托管
    │   ├── workbench/          # 值班台
    │   └── ws/                 # WebSocket 实时指标
    ├── main/resources/         # application.yml、geoip 资源
    └── test/                   # 单元测试与 H2 / HTTP 替身测试
```

## 环境要求

- JDK 21（注意：若本机默认 `JAVA_HOME` 不是 JDK 21，需显式指定）
- Maven 3.9+
- MySQL 8+（状态库，需提前建库）
- VictoriaMetrics（时序库，默认 `http://127.0.0.1:8428`）
- VictoriaLogs（日志后端，可选；`logVictoriaLogs.addr` 为空表示不启用）

## 构建与测试

```bash
# 运行全部单元测试（本机 JDK 21 不在默认 JAVA_HOME 时需指定）
JAVA_HOME="C:/Program Files/Java/jdk-21" mvn -o test

# 打包可执行 JAR
JAVA_HOME="C:/Program Files/Java/jdk-21" mvn -o -DskipTests package

# 本地启动（读取 src/main/resources/application.yml，环境变量覆盖）
JAVA_HOME="C:/Program Files/Java/jdk-21" mvn -o spring-boot:run
```

测试使用 H2 与 JDK `HttpServer` 替身模拟状态库、时序库与日志后端，不依赖外部服务。

## 配置说明

全部配置统一放在 Spring Boot 的 `application.yml` 中，业务配置位于 `beichen` 段，监听端口使用 Spring 标准的 `server.port`。内置的 `src/main/resources/application.yml` 给出默认值与环境变量占位符；生产环境可用外部 `application.yml` 覆盖：

```bash
java -jar beichen-server.jar \
  --spring.config.additional-location=file:/etc/monitor-server/application.yml
```

常用环境变量：`BEICHEN_PORT`（监听端口）、`BEICHEN_DB_DSN`（状态库连接串）、`BEICHEN_TSDB_ADDR`（时序库地址）、`BEICHEN_LOG_ADDR`（VictoriaLogs 地址）、`BEICHEN_AUTH_ENABLED` / `BEICHEN_AUTH_USERNAME` / `BEICHEN_AUTH_PASSWORD` / `BEICHEN_AUTH_SECRET`、`BEICHEN_AGENT_AUTH_ENABLED` / `BEICHEN_AGENT_AUTH_SECRET`、`BEICHEN_WEB_DIR`、`BEICHEN_DATA_DIR` 等。

```yaml
server:
  port: 18080
beichen:
  tsdb:
    addr: "http://127.0.0.1:8428"
  database:
    dsn: "jdbc:mysql://127.0.0.1:3306/beichen?useUnicode=true&characterEncoding=utf8"
    master-key-file: "./master.key"
  log-victoria-logs:
    addr: "http://127.0.0.1:9428"
  audit-key-file: "./audit.key"
  web-dir: "/etc/monitor-server/web"
  auth:
    enabled: false
    username: admin
    password: ""
    secret: "change-me"
  agent-auth:
    enabled: false
    secret: ""
```

### 主要字段

| 字段 | 默认值 | 说明 |
|---|---|---|
| `server.port` | `18080` | 监听端口，环境变量 `BEICHEN_PORT` 可覆盖 |
| `beichen.tsdb.backend` | `victoriametrics` | 时序库类型 |
| `beichen.tsdb.addr` | `http://127.0.0.1:8428`（必填） | 时序库写入地址 |
| `beichen.tsdb.query-addr` | 同 `addr` | 查询地址，可单独指定 |
| `beichen.tsdb.write-path` / `query-path` / `query-range-path` | `/api/v1/write`、`/api/v1/query`、`/api/v1/query_range` | Prometheus 兼容路径 |
| `beichen.tsdb.write-timeout` / `query-timeout` | `10` / `30` | 超时（秒） |
| `beichen.database.driver` | `mysql` | 状态库驱动（当前仅支持 mysql） |
| `beichen.database.dsn` | 空（必填） | JDBC URL（也兼容 `user:pass@tcp(host:port)/db` 形式） |
| `beichen.database.max-open-conns` / `max-idle-conns` / `conn-max-lifetime-seconds` | `20` / `10` / `1800` | 连接池参数 |
| `beichen.database.master-key-file` | 空 | 配置文档加密主密钥文件路径 |
| `beichen.audit-key-file` | `/etc/monitor-server/audit.key` | 审计链 HMAC 密钥文件 |
| `beichen.log-victoria-logs.addr` | 空（不启用） | VictoriaLogs 地址 |
| `beichen.log-victoria-logs.write-timeout` / `query-timeout` | `10` / `30` | 超时（秒） |
| `beichen.log-victoria-logs.max-body-bytes` | `4194304`（4 MiB） | 单次日志上报体上限 |
| `beichen.log-victoria-logs.upload-rate-bps` | `1048576`（1 MiB/s） | 日志上传限速 |
| `beichen.auth.enabled` | `false` | 是否启用管理端登录认证 |
| `beichen.auth.username` | 空 | 初始管理员用户名 |
| `beichen.auth.password` | 空 | 初始管理员密码哈希，格式 `sm3:<saltHex>:<hashHex>` |
| `beichen.auth.secret` | 空（为空时启动自动生成） | 会话 Token 签名密钥 |
| `beichen.agent-auth.enabled` | `false` | 是否要求 Agent 上行与下载携带密钥 |
| `beichen.agent-auth.secret` | 空（为空时启动自动生成） | Agent 共享密钥（请求头 `X-Agent-Secret`） |
| `beichen.web-dir` | 空 | Vue 前端构建产物目录；为空时不托管前端 |
| `beichen.offline-timeout` | `60` | 节点离线判定阈值（秒） |
| `beichen.agent-bin-dir` | `./dist` | Agent 二进制与版本标记分发目录 |
| `beichen.agent-script-path` | `./deploy/agent-install.sh` | Agent 安装脚本路径 |
| `beichen.data-dir` | `/var/lib/monitor-server` | 运行时数据目录 |
| `beichen.report-dir` | `<dataDir>/reports` | 巡检报告输出目录 |
| `beichen.geoip-file` | `<dataDir>/geoip/ip2region_v4.xdb` | IP 地理库覆盖文件路径 |
| `beichen.self-config-path` | `/etc/monitor-server/application.yml` | 升级前备份的外部配置文件路径 |
| `beichen.upgrade.enabled` | `true` | 是否启用 Server 自身升级 |
| `beichen.upgrade.dir` | `<dataDir>/upgrades` | 升级工作目录 |
| `beichen.upgrade.bin-dir` | `/usr/local/bin` | 升级二进制目标目录 |
| `beichen.upgrade.backup-keep` | `3` | 保留备份份数 |
| `beichen.upgrade.use-systemd` | `true` | 是否通过 `systemctl` 重启 |
| `beichen.upgrade.service` | `monitor-server.service` | systemd 服务名 |

> `beichen.auth.enabled=true` 时 `beichen.auth.password` 必须为 `sm3:<saltHex>:<hashHex>`；`beichen.agent-auth.enabled=true` 时 Agent 上报必须携带匹配的 `X-Agent-Secret`。AI 助手配置不在 `application.yml` 中，而是通过 `/api/v1/ai/config` 存状态库，默认关闭。

## 启动与部署

### 本地启动

```bash
JAVA_HOME="C:/Program Files/Java/jdk-21" mvn -o spring-boot:run
```

默认监听 `:18080`，健康检查：`GET /healthz`。

### dev-server 部署

dev-server 上通过常驻 systemd unit `beichen-server.service` 运行：

- 可执行 JAR：`/opt/beichen/beichen-server.jar`
- 配置文件：`/etc/monitor-server/application.yml`（通过 `--spring.config.additional-location=file:/etc/monitor-server/application.yml` 加载）
- 前端静态目录：`/etc/monitor-server/web`（对应 `webDir`）
- 端口：`8080`

### 健康与就绪检查

| 接口 | 说明 |
|---|---|
| `GET /healthz` | 存活检查，返回服务状态 |
| `GET /readyz` | 就绪检查：校验时序库、状态库与告警评估循环，任一失败返回 503 |
| `GET /api/v1/version` | 返回 Server 版本、名称与 CDN 中最新 Agent 版本 |
| `GET /api/v1/status` | 免登录对外状态页（仅公开且启用的拨测任务） |

### 首轮冒烟

服务启动并连接好 MySQL、VictoriaMetrics 后：

```bash
BASE=http://127.0.0.1:18080 AGENT_SECRET=agent-secret bash scripts/smoke.sh
```

脚本依次检查健康接口、用样例报文上报一个节点、查询节点列表与指标区间。

## 接口概览

所有业务接口位于 `/api/v1/**`，管理端登录后使用 Cookie `beichen_token` 认证；未启用认证时操作人记为 `anonymous`。主要接口分组如下：

| 前缀 | 能力 |
|---|---|
| `/api/v1/login`、`/logout`、`/auth/me`、`/auth/change-password`、`/auth-info` | 登录、会话与当前用户 |
| `/api/v1/permissions/catalog`、`/api/v1/auth/**` | RBAC 权限目录、用户与角色管理 |
| `/api/v1/report`、`/api/v1/query/**`、`/api/v1/nodes/**`、`/api/v1/processes` | Agent 上报、指标查询、节点与进程 |
| `/api/v1/logs/**` | 日志写入、查询、字段目录与规则模板 |
| `/api/v1/alerts/**`、`/api/v1/alert-pipeline`、`/grouping`、`/inhibit`、`/maintenance`、`/notify` | 告警规则、评估、通知、协作处置、分组、抑制与维护 |
| `/api/v1/assets/**`、`/api/v1/asset-types/**` | 资产台账、变更、关系拓扑与导出 |
| `/api/v1/ops/**`、`/api/v1/approvals/**` | 下行操作、文件分发与高风险审批 |
| `/api/v1/inspect/**` | 配置巡检、标杆、快照与周期调度 |
| `/api/v1/dialtest/**` | 服务拨测任务与最新结果 |
| `/api/v1/security/**` | 安全监测、基线、护栏风险与合规导出 |
| `/api/v1/container/docker/**`、`/api/v1/container/k8s/**` | Docker 与 Kubernetes 管理面 |
| `/api/v1/middleware/**`、`/api/v1/host` 相关 | 中间件视图、实例与 Nginx 访问分析。通用实例查询和 Docker 容器列表未传 `hostname`、`node` 时汇总当前用户可见的主机；指定节点时仅查询该节点，不匹配则返回空列表。 |
| `/api/v1/dashboards/**`、`/api/v1/screen/**`、`/api/v1/ui/**`、`/api/v1/workbench/**` | 仪表盘、大屏、界面设置与值班台 |
| `/api/v1/system/**`、`/api/v1/self/status` | 系统设置、数据保留、自监控与升级 |
| `/api/v1/ai/**` | AI 配置、连通性测试、健康分析与问答 |
| `/api/v1/audit/**` | 审计事件、导出与完整性校验 |
| `/install/agent-install.sh`、`/bin/**` | Agent 安装脚本与二进制分发（`/bin/**` 支持鉴权与 HMAC 摘要） |

完整接口字段与权限点见前端工程及源码中的 `@RequirePermission` 注解。

## AI 助手

- **默认关闭**，配置通过 `GET/PUT /api/v1/ai/config` 管理并持久化在状态库；`POST /api/v1/ai/config/test` 测试连通性。
- 配置项：`enabled`、`baseUrl`（OpenAI 兼容端点）、`model`、`apiKey`、`timeoutSeconds`、`maxTokens`、`temperature` 等。**API Key 只写不读**：查询接口恒返回空串，保存时留空表示沿用旧值。
- `GET /api/v1/ai/analysis` 返回模型生成的诊断结论与 `stats` 态势统计（主机在线/离线、活跃告警与 Top 告警、拨测任务与故障明细），按当前登录用户的资源范围裁剪，供前端图表与建议卡片使用。
- `POST /api/v1/ai/chat` 提供运维问答。

## 权限、审计与安全

- **认证**：登录成功后写入 `beichen_token` Cookie；`auth.secret` 为空时启动自动生成随机密钥（重启后旧会话失效）。
- **权限**：接口通过 `@RequirePermission("...")` 声明权限点，权限目录由 `/api/v1/permissions/catalog` 下发；资源范围按节点分组与业务标签取交集，服务端强校验。
- **高风险操作**：开启审批后，写操作提交返回 202「待审批」而不直接下发；不可自批，批准人需具备对应底层权限，批准后以申请人身份执行。
- **审计**：链式 HMAC 防篡改，密钥来自 `auditKeyFile`；`/api/v1/audit/verify` 校验完整性并返回结构化断点。
- **敏感信息**：配置文档与通知渠道敏感字段使用 AES-GCM 落库，主密钥来自 `beichen.database.master-key-file`；通知配置查询接口对敏感字段脱敏。

## 版本、Agent 分发与升级

- Server 与 Agent 为独立工程，不再共用版本号。
- 最新 Agent 版本以 CDN 版本标记 `<agentBinDir>/agent/VERSION` 为准，`GET /api/v1/version` 的 `agent` 字段返回该值；文件缺失时不提示更新。
- 升级包 `manifest.json` 的 `agent` 组件可写 `version`（缺省用升级包 `version`）；应用含 agent 组件的升级包时，服务端替换 `agent/linux/<arch>/agent` 并写入 `agent/VERSION`，仅含 agent 的包不会重启 Server。
- 主机升级通过 `/api/v1/nodes/{name}/upgrade` 或批量接口下发：服务端按 CDN 二进制 SHA256 下发 `upgrade` 指令，Agent 从 `/bin/linux/<arch>/agent` 下载并校验 SHA256/HMAC 后自替换重启，上报摘要与目标一致即判定完成。
- Server 自身升级支持升级包上传与 manifest/版本/路径/摘要校验、应用时备份配置与组件替换/失败回滚、重启与历史记录、归档列表与回退（`system:upgrade` 审批门禁）。当前按既有部署布局替换二进制并调用 systemd，JAR/JRE 布局适配后续承接；前端「版本升级」页当前仅开放 Agent 升级，Server 升级页签为占位。

## 相关工程

- 前端：`../beichen-web`（Vue 3 + Vite + Element Plus + ECharts）
- Agent：`../beichen-agent`（Go，Linux 各架构采集与上报）
- 开发态前端代理到本服务 `:18080`；生产态把前端 `dist/` 放到 `webDir`（dev-server 为 `/etc/monitor-server/web`）。

## 验收记录

- [2026-12-13 首轮验证验收](docs/acceptance/2026-12-13-phase1.md)
