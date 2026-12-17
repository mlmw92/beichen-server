# 北辰 Server

北辰运维平台的 Java Server。当前为首轮验证阶段，已实现健康检查、登录、Agent 指标上报、节点注册、指标查询与实时指标 WebSocket。

## 环境

- JDK 21
- Maven 3.9+
- MySQL 8+（状态库）
- VictoriaMetrics（时序库）

## 构建与测试

```bash
JAVA_HOME="C:/Program Files/Java/jdk-21" mvn -o test
```

## 配置

复制 `server.example.yaml` 为 `server.yaml`，按环境填写数据库 DSN 与时序库地址。`server.yaml` 与既有英招格式一致：

- `database.dsn` 使用 Go 风格 DSN，例如 `user:password@tcp(127.0.0.1:3306)/yingzhao?parseTime=true`。
- `auth.enabled=true` 时，`auth.password` 必须是 `sm3:<saltHex>:<hashHex>` 格式。
- `agentAuth.enabled=true` 时，Agent 上报必须携带匹配的 `X-Agent-Secret`。

## 启动

```bash
JAVA_HOME="C:/Program Files/Java/jdk-21" mvn -o spring-boot:run
```

默认监听 `:18080`。健康检查：`GET /healthz`。

dev-server 上通过常驻 systemd unit `beichen-server.service` 运行（`/opt/beichen/beichen-server.jar`，配置 `/etc/monitor-server/server.yaml`，端口 `8080`）。验收与实机联调记录见 `docs/acceptance/2026-12-13-phase1.md`。

## 首轮冒烟

服务启动并连接好 MySQL、VictoriaMetrics 后：

```bash
bash scripts/smoke.sh
```

脚本会依次检查健康接口、上报一个样例节点、查询节点列表与指标区间。

## 前端

前端为独立工程 `E:\gitProject\beichen-web`（Vue 3 + Vite）。开发态代理到本服务 `:18080`；生产态把其 `dist/` 放到 `server.yaml` 的 `webDir`。

## Agent 独立发版与更新

Server 与 Agent 已拆分为独立工程（Agent 见 `E:\gitProject\beichen-agent`），不再共用版本号：

- 最新 Agent 版本以 CDN 版本标记 `<agentBinDir>/agent/VERSION` 为准，`GET /api/v1/version` 返回 `agent` 字段；主机列表用节点上报的 Agent 版本与该字段比较显示更新红点，文件缺失时不提示更新（不回退到 Server 版本）。
- 升级包 `manifest.json` 的 `agent` 组件可写 `version`（缺省用升级包 `version`）；应用包含 agent 组件的升级包时，服务端替换 `agent/linux/<arch>/agent` 并写入 `agent/VERSION`，仅含 agent 的包不会重启 Server。
- 前端「版本升级」页已拆分为「Agent 升级」与「Server 升级」两个页签：当前仅开放 Agent 升级（上传并应用仅含 agent 组件的升级包，不重启 Server，应用后到主机列表逐个/批量下发升级）；Server 升级与回退后期再做，页签内仅显示占位说明。后端升级接口与回退能力保留。
- 主机升级仍通过 `/api/v1/nodes/{name}/upgrade` 或批量升级下发：服务端按 CDN 二进制 SHA256 下发 `upgrade` 指令，Agent 从 `/bin/linux/<arch>/agent` 下载、校验 SHA256/HMAC 后自替换并重启，上报的新摘要与目标一致即判定完成。

## 当前范围

已实现指标上报与查询、主机页、集中日志（VictoriaLogs 写入与检索、日志资产映射 `assets`/`podAssets`）、Ops 下行操作（只读动作、`svc.restart` 写动作与 `file.push` 文件分发（上传/引用/领取注入）、危险参数规则、写动作审批门禁与审计）、多用户 RBAC、配置文档加密、审计链、资产发现与语言配置、告警规则/评估/通知/协作处置/分组/抑制/维护窗口/重启后活跃状态恢复、配置巡检与周期调度、服务拨测与对外状态页（含 `dialtest-`/`dialcert-` 告警对账关闭）、安全监测/入侵防御与合规矩阵导出、高风险操作双人复核（审批）、节点 Agent 在线升级（单节点/批量、审批门禁、上报响应下发升级指令）与安装脚本/二进制分发（`/install/agent-install.sh`、`/bin/**` 鉴权与 HMAC 摘要）、Docker 管理面（端点清单、Server 直连 daemon 的只读查询与白名单投影、容器/镜像写操作、审批门禁与审计）、Kubernetes 管理面（`k8s-live.yaml` 直连 apiserver 的工作负载/Pod/事件/对象/日志查询与白名单投影、重启/扩缩容/删除 Pod 写操作、`/api/v1/container/k8s/clusters` 聚合、审批门禁与审计）、巡检报告导出（日/周/月报 HTML 生成与下载、历史列表与删除、按资源范围与权限跳过章节、资产/容器/日志/安全/中间件/主机章节、周期化调度与立即生成）、Server 自身升级（tar.gz 升级包上传与 manifest/版本/路径/摘要校验、应用时备份配置与组件替换/失败回滚、重启与历史记录、归档列表与删除、回退到历史版本、`system:upgrade` 审批门禁；当前按 Go 版目标布局替换二进制并调用 systemd，JAR/JRE 布局适配按 P5 承接；前端「版本升级」页当前仅开放 Agent 升级包上传与应用，Server 升级页签为后期再做占位）。
