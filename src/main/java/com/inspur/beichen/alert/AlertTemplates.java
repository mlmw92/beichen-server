package com.inspur.beichen.alert;

import java.util.List;

/**
 * 可复用的告警规则模板目录（65 条，按 templateGroup 分组），由 Go 版
 * {@code alert.DefaultTemplates()} 生成，两版必须保持一致。
 *
 * <p>模板库回答「可以配什么」；自动创建只取 {@link #seededNames()} 这一小部分
 * 跨环境普遍成立的规则，避免升级时把用户规则列表塞满。</p>
 */
public final class AlertTemplates {

    /** 工具类，禁止实例化。 */
    private AlertTemplates() {
    }

    /** 返回全部内置告警规则模板（65 条）。 */
    public static List<AlertRule> defaults() {
        return List.of(
                AlertRule.builder().name("CPU 使用率过高").templateGroup("主机").metric("cpu_usage").operator(">").threshold(85).forDuration("5m").severity("warning").scope("all").enabled(true).desc("持续 5 分钟 > 85%。偶发尖峰是正常的，用 For 过滤掉；长期偏高优先看是哪个进程").build(),
                AlertRule.builder().name("内存使用率过高").templateGroup("主机").metric("mem_used_percent").operator(">").threshold(90).forDuration("5m").severity("warning").scope("all").enabled(true).desc("> 90% 且持续 5 分钟。注意 Linux 会把缓存计入已用，判断真实余量看 mem_available_bytes").build(),
                AlertRule.builder().name("磁盘使用率过高").templateGroup("主机").metric("disk_used_percent").operator(">").threshold(85).forDuration("5m").severity("critical").scope("all").enabled(true).desc("> 85% 即 critical：磁盘写满会让日志、数据库同时不可用。该指标已做真实磁盘汇总，不会因某个小分区误报").build(),
                AlertRule.builder().name("系统负载过高").templateGroup("主机").metric("load1").operator(">").threshold(8).forDuration("5m").severity("warning").scope("all").enabled(true).desc("阈值应按 CPU 核数调整，建议设为「核数 × 2」（8 核机器用 16）").build(),
                AlertRule.builder().name("Swap 使用率过高").templateGroup("主机").metric("swap_used_percent").operator(">").threshold(50).forDuration("10m").severity("warning").scope("all").enabled(true).desc("Swap 被大量占用通常意味着物理内存不足，会连带把数据库延迟拖高").build(),
                AlertRule.builder().name("可用内存不足").templateGroup("主机").metric("mem_available_bytes").operator("<").threshold(5.36870912e+08).forDuration("5m").severity("warning").scope("all").enabled(true).desc("可用内存（含可回收缓存）低于 512MiB。注意方向是「越小越糟」，故用小于号").build(),
                AlertRule.builder().name("TCP 重传速率过高").templateGroup("主机").metric("tcp_retransmit_rate").operator(">").threshold(100).forDuration("5m").severity("warning").scope("all").enabled(true).desc("持续重传说明链路质量或网卡有问题；内网正常水位通常接近 0").build(),
                AlertRule.builder().name("主机离线").templateGroup("主机").type("node_offline").forDuration("5m").severity("critical").scope("all").enabled(true).escalation(new Escalation(true, 15, "critical", 30, List.of())).desc("Agent 心跳超时；这是「这台机器整个不见了」的总开关").build(),
                AlertRule.builder().name("MySQL 服务离线").templateGroup("MySQL").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("mysql").desc("mysql_instance_up 归零").build(),
                AlertRule.builder().name("MySQL 主从切换").templateGroup("MySQL").type("role_change").forDuration("0s").severity("warning").scope("all").enabled(true).service("mysql").topology("cluster").escalation(new Escalation(true, 10, "critical", 0, List.of())).desc("角色标签发生变化：可能是故障切换，也可能是有人手工操作").build(),
                AlertRule.builder().name("MySQL 集群状态损坏").templateGroup("MySQL").type("cluster_fault").forDuration("2m").severity("critical").scope("all").enabled(true).service("mysql").topology("cluster").escalation(new Escalation(true, 10, "critical", 20, List.of())).desc("Group Replication 无主或成员视图不一致（脑裂）").build(),
                AlertRule.builder().name("MySQL 主从延迟过大").templateGroup("MySQL").metric("mysql_seconds_behind_master").operator(">").threshold(30).forDuration("5m").severity("warning").scope("all").enabled(true).desc("从库落后主库 30 秒以上。读流量打到从库时会造成「读到旧数据」，比停机更难排查").build(),
                AlertRule.builder().name("MySQL 连接数接近上限").templateGroup("MySQL").metric("mysql_threads_connected").operator(">").threshold(400).forDuration("5m").severity("warning").scope("all").enabled(true).desc("建议设为 mysql_max_connections 的 80%（默认上限 500 时约 400）；打满会出现客户端连接被拒").build(),
                AlertRule.builder().name("MySQL 缓冲池命中率过低").templateGroup("MySQL").metric("mysql_innodb_buffer_pool_hit_rate").operator("<").threshold(95).forDuration("10m").severity("warning").scope("all").enabled(true).desc("低于 95% 说明缓冲池装不下热数据，磁盘读会明显增多；优先排查 pg 大小与慢 SQL").build(),
                AlertRule.builder().name("MySQL 查询延迟过高").templateGroup("MySQL").metric("mysql_query_latency_ms").operator(">").threshold(200).forDuration("5m").severity("warning").scope("all").enabled(true).desc("按模板调整：OLTP 业务通常 50~200ms 就该关注").build(),
                AlertRule.builder().name("PostgreSQL 服务离线").templateGroup("PostgreSQL").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("postgres").desc("postgres_instance_up 归零").build(),
                AlertRule.builder().name("PostgreSQL 主从切换").templateGroup("PostgreSQL").type("role_change").forDuration("0s").severity("warning").scope("all").enabled(true).service("postgres").topology("replication").desc("角色标签发生变化：可能是故障切换（此时应立即确认新主库可用），也可能是人工操作").build(),
                AlertRule.builder().name("PostgreSQL 复制延迟过大").templateGroup("PostgreSQL").metric("postgres_replication_lag_bytes").operator(">").threshold(6.7108864e+07).forDuration("5m").severity("warning").scope("all").enabled(true).desc("落后超过 64MiB（按 WAL 字节数衡量）").build(),
                AlertRule.builder().name("PostgreSQL 缓存命中率过低").templateGroup("PostgreSQL").metric("postgres_cache_hit_ratio").operator("<").threshold(95).forDuration("10m").severity("warning").scope("all").enabled(true).desc("低于 95% 说明 shared_buffers 偏小或存在大量全表扫描").build(),
                AlertRule.builder().name("Redis 服务离线").templateGroup("Redis").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("redis").desc("redis_instance_up 归零").build(),
                AlertRule.builder().name("Redis 内存使用率过高").templateGroup("Redis").metric("redis_used_memory_percent").operator(">").threshold(85).forDuration("5m").severity("warning").scope("all").enabled(true).desc("相对 maxmemory 的占用；未设置 maxmemory 时该指标不可用，用 redis_used_memory 自行设绝对值").build(),
                AlertRule.builder().name("Redis 命中率过低").templateGroup("Redis").metric("redis_hit_rate").operator("<").threshold(80).forDuration("10m").severity("warning").scope("all").enabled(true).desc("命中率骤降往往是键过期策略或缓存穿透引起的").build(),
                AlertRule.builder().name("Redis 内存碎片率过高").templateGroup("Redis").metric("redis_memory_fragmentation_ratio").operator(">").threshold(1.5).forDuration("15m").severity("warning").scope("all").enabled(true).desc("持续 > 1.5 说明碎片严重，可开启 activedefrag 或安排重启").build(),
                AlertRule.builder().name("Redis 连接数接近上限").templateGroup("Redis").metric("redis_connected_clients").operator(">").threshold(800).forDuration("5m").severity("warning").scope("all").enabled(true).desc("建议设为 redis_maxclients 的 80%（默认 10000 时约 8000）；触顶会出现连接被拒").build(),
                AlertRule.builder().name("Redis 主从延迟过大").templateGroup("Redis").metric("redis_replication_lag").operator(">").threshold(10).forDuration("5m").severity("warning").scope("all").enabled(true).desc("从库落后 10 秒以上；过大会让故障切换时丢数据，也会读到旧值").build(),
                AlertRule.builder().name("Redis 集群槽位异常").templateGroup("Redis").metric("redis_cluster_slots_fail").operator(">").threshold(0).forDuration("5m").severity("critical").scope("all").enabled(true).desc("存在故障槽位意味着这部分键彻底不可用").build(),
                AlertRule.builder().name("Nginx 服务离线").templateGroup("Nginx").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("nginx").desc("nginx_instance_up 归零").build(),
                AlertRule.builder().name("Nginx 连接丢弃速率过高").templateGroup("Nginx").metric("nginx_connection_drop_rate").operator(">").threshold(1).forDuration("5m").severity("warning").scope("all").enabled(true).desc("accepts 与 handled 的差值持续增长，说明 backlog 打满、有连接被丢").build(),
                AlertRule.builder().name("Nginx 活跃连接数过高").templateGroup("Nginx").metric("nginx_active_connections").operator(">").threshold(5000).forDuration("5m").severity("warning").scope("all").enabled(true).desc("按 worker_connections 总量调整").build(),
                AlertRule.builder().name("Kafka 服务离线").templateGroup("Kafka").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("kafka").desc("kafka_instance_up 归零；按 Broker 实例维度判定").build(),
                AlertRule.builder().name("Kafka 副本不足分区").templateGroup("Kafka").metric("kafka_under_replicated_partitions").operator(">").threshold(0).forDuration("5m").severity("warning").scope("all").enabled(true).desc("持续不为 0：有 Broker 掉线或磁盘故障，副本机制暂时失效").build(),
                AlertRule.builder().name("Kafka 离线分区").templateGroup("Kafka").metric("kafka_offline_partitions").operator(">").threshold(0).forDuration("2m").severity("critical").scope("all").enabled(true).desc("任何非 0 都意味着这部分分区不可读写").build(),
                AlertRule.builder().name("Kafka 消费积压过大").templateGroup("Kafka").metric("kafka_consumer_lag_max").operator(">").threshold(100000).forDuration("10m").severity("warning").scope("all").enabled(true).desc("取所有消费组里的最大积压，最贴近「业务是否在堆积」；阈值按业务吞吐调整").build(),
                AlertRule.builder().name("Kafka Controller 异常").templateGroup("Kafka").metric("kafka_active_controller_count").operator("!=").threshold(1).forDuration("2m").severity("critical").scope("all").enabled(true).desc("正常恒为 1；大于 1 是脑裂，为 0 表示无主，都会导致元数据操作失败").build(),
                AlertRule.builder().name("Elasticsearch 集群非 green").templateGroup("Elasticsearch").metric("es_cluster_status").operator(">=").threshold(1).forDuration("5m").severity("warning").scope("all").enabled(true).desc("yellow：副本分片未分配，数据还在但没有冗余").build(),
                AlertRule.builder().name("Elasticsearch 集群 red").templateGroup("Elasticsearch").metric("es_cluster_status").operator(">=").threshold(2).forDuration("2m").severity("critical").scope("all").enabled(true).desc("red：主分片缺失，部分数据不可读写").build(),
                AlertRule.builder().name("Elasticsearch 未分配分片").templateGroup("Elasticsearch").metric("es_unassigned_shards").operator(">").threshold(0).forDuration("10m").severity("warning").scope("all").enabled(true).desc("yellow/red 的直接原因；持续不为 0 优先看磁盘水位与分片分配策略").build(),
                AlertRule.builder().name("ClickHouse 服务离线").templateGroup("ClickHouse").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("clickhouse").desc("clickhouse_instance_up 归零").build(),
                AlertRule.builder().name("ClickHouse 合并积压").templateGroup("ClickHouse").metric("clickhouse_merges_running").operator(">").threshold(20).forDuration("10m").severity("warning").scope("all").enabled(true).desc("合并长期排队说明写入过快或分区粒度过细").build(),
                AlertRule.builder().name("Nacos 服务离线").templateGroup("Nacos").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("nacos").desc("注册中心不可用会让服务发现整体失效").build(),
                AlertRule.builder().name("ZooKeeper 服务离线").templateGroup("ZooKeeper").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("zookeeper").desc("zookeeper_instance_up 归零；ZK 掉节点会影响依赖它的注册中心与协调服务").build(),
                AlertRule.builder().name("ZooKeeper 请求排队").templateGroup("ZooKeeper").metric("zookeeper_outstanding_requests").operator(">").threshold(10).forDuration("5m").severity("warning").scope("all").enabled(true).desc("持续排队说明请求处理跟不上，常见于磁盘慢或快照/事务日志同盘").build(),
                AlertRule.builder().name("RabbitMQ 服务离线").templateGroup("RabbitMQ").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("rabbitmq").desc("rabbitmq_instance_up 归零").build(),
                AlertRule.builder().name("RabbitMQ 队列积压").templateGroup("RabbitMQ").metric("rabbitmq_queue_messages").operator(">").threshold(10000).forDuration("10m").severity("warning").scope("all").enabled(true).desc("积压持续增长说明消费者跟不上生产").build(),
                AlertRule.builder().name("RabbitMQ 文件描述符接近上限").templateGroup("RabbitMQ").metric("rabbitmq_fd_used").operator(">").threshold(50000).forDuration("10m").severity("warning").scope("all").enabled(true).desc("接近 ulimit 时会出现连接被拒").build(),
                AlertRule.builder().name("RocketMQ 服务离线").templateGroup("RocketMQ").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("rocketmq").desc("rocketmq_instance_up 归零").build(),
                AlertRule.builder().name("RocketMQ 消息积压").templateGroup("RocketMQ").metric("rocketmq_message_accumulation").operator(">").threshold(10000).forDuration("10m").severity("warning").scope("all").enabled(true).desc("积压超过 1 万条且持续 10 分钟；按业务吞吐与可接受延迟调整").build(),
                AlertRule.builder().name("MongoDB 服务离线").templateGroup("MongoDB").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("mongodb").desc("mongodb_up 归零").build(),
                AlertRule.builder().name("MongoDB 副本延迟过大").templateGroup("MongoDB").metric("mongodb_repl_lag").operator(">").threshold(10).forDuration("5m").severity("warning").scope("all").enabled(true).desc("从节点落后 10 秒以上；过大会让「读从库」拿到旧数据").build(),
                AlertRule.builder().name("FastDFS 服务离线").templateGroup("FastDFS").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("fastdfs").desc("fastdfs_up 归零（Tracker/Storage 整体不可用）").build(),
                AlertRule.builder().name("FastDFS Storage 掉线").templateGroup("FastDFS").metric("fastdfs_storage_offline_count").operator(">").threshold(0).forDuration("5m").severity("warning").scope("all").enabled(true).desc("有 Storage 节点离线，存储容量与冗余随之下降").build(),
                AlertRule.builder().name("Docker 容器离线").templateGroup("Docker").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("docker").desc("注意：容器退出不会从实例清单消失，该规则按容器存活指标判定").build(),
                AlertRule.builder().name("Kubernetes 集群离线").templateGroup("Kubernetes").type("service_down").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).service("k8s").desc("k8s_cluster_up 归零：采集侧连不上 apiserver").build(),
                AlertRule.builder().name("Kubernetes 集群状态损坏").templateGroup("Kubernetes").type("cluster_fault").forDuration("2m").severity("critical").scope("all").enabled(true).service("k8s").topology("cluster").desc("就绪节点数低于期望或出现分裂状态").build(),
                AlertRule.builder().name("Kubernetes 异常 Deployment").templateGroup("Kubernetes").metric("k8s_deployments_unhealthy").operator(">").threshold(0).forDuration("10m").severity("warning").scope("all").enabled(true).desc("就绪副本数未达期望，通常是镜像拉取或探针失败").build(),
                AlertRule.builder().name("Kubernetes Pending Pod 过多").templateGroup("Kubernetes").metric("k8s_pods_pending").operator(">").threshold(10).forDuration("10m").severity("warning").scope("all").enabled(true).desc("长期 Pending 通常是资源不足或调度约束无法满足").build(),
                AlertRule.builder().name("Kubernetes 节点未就绪").templateGroup("Kubernetes").metric("k8s_node_ready").operator("<").threshold(1).forDuration("5m").severity("critical").scope("all").enabled(true).desc("带节点维度；任一节点 NotReady 都会触发").build(),
                AlertRule.builder().name("拨测失败").templateGroup("拨测与证书").metric("dial_test_up").operator("<=").threshold(0).forDuration("3m").severity("critical").scope("all").enabled(true).desc("任务按拨测任务维度上报；失败即业务入口不可达").build(),
                AlertRule.builder().name("拨测延迟过高").templateGroup("拨测与证书").metric("dial_test_latency").operator(">").threshold(2000).forDuration("5m").severity("warning").scope("all").enabled(true).desc("端到端耗时（含 DNS 与 TLS 握手），按业务 SLO 调整").build(),
                AlertRule.builder().name("证书即将到期").templateGroup("拨测与证书").metric("dial_test_cert_expiry").operator("<").threshold(15).forDuration("1h").severity("warning").scope("all").enabled(true).desc("剩余天数小于 15 天。方向是越小越糟，务必用小于号——设成大于号会让规则永不触发（静默失效）").build(),
                AlertRule.builder().name("证书已过期").templateGroup("拨测与证书").metric("dial_test_cert_expiry").operator("<").threshold(1).forDuration("5m").severity("critical").scope("all").enabled(true).desc("剩余不足 1 天：浏览器已开始拦截").build(),
                AlertRule.builder().name("端口不可达").templateGroup("拨测与证书").metric("port_up").operator("<=").threshold(0).forDuration("5m").severity("critical").scope("all").enabled(true).desc("Agent 侧 TCP 探测失败；按被探测端口维度上报").build(),
                AlertRule.builder().name("日志采集不可用").templateGroup("集中日志").metric("log_up").operator("<=").threshold(0).forDuration("10m").severity("warning").scope("all").enabled(true).desc("该来源本轮所有路径都读不到（文件被轮转/权限变化/路径写错）——「配了却没有数据」的第一现场信号").build(),
                AlertRule.builder().name("日志采集丢弃").templateGroup("集中日志").metric("log_dropped_total").operator(">").threshold(0).forDuration("10m").severity("warning").scope("all").enabled(true).desc("触发单轮上限或解析异常时会计数；丢弃是正常结果，但不该持续发生").build(),
                AlertRule.builder().name("安全事件").templateGroup("安全").type("security_event").forDuration("0s").severity("warning").scope("all").enabled(true).desc("覆盖 root 登录、空口令、防火墙关闭、fail2ban 未运行等基线项与暴力破解等事件").build()
        );
    }

    /** 全新安装 / 版本升级时自动创建的模板名（DefaultTemplates 的子集）。 */
    public static List<String> seededNames() {
        return List.of(
                "CPU 使用率过高",
                "内存使用率过高",
                "磁盘使用率过高",
                "系统负载过高",
                "主机离线",
                "MySQL 服务离线",
                "Redis 服务离线",
                "Nginx 服务离线",
                "Kafka 服务离线",
                "Kubernetes 集群离线",
                "PostgreSQL 服务离线",
                "MySQL 主从切换",
                "PostgreSQL 主从切换",
                "MySQL 集群状态损坏",
                "Kubernetes 集群状态损坏",
                "Elasticsearch 集群非 green",
                "Kafka 消费积压过大",
                "拨测失败",
                "证书即将到期",
                "安全事件"
        );
    }
}
