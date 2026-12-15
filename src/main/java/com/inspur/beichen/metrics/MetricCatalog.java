package com.inspur.beichen.metrics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 指标目录，逐字对照英招 Go 版 internal/server/metrics 的注册表（288 条）。
 * 名称必须与 Agent/Server 实际写入时序库的名字一致：写错不会报错，只会让
 * 指标浏览查不到数据、按目录配的告警规则永不触发。
 */
public final class MetricCatalog {

    /** 按分类分组的选择器视图（带中文分类名）。 */
    public record CategoryView(String key, String title, List<MetricMeta> metrics) {
    }

    private static final List<MetricMeta> ALL = List.of(
            new MetricMeta("cpu_usage", "CPU 使用率", "cpu", "%", "area", "采样周期内的 CPU 总使用率", "high", null, null),
            new MetricMeta("cpu_cores", "CPU 核数", "cpu", "核", "gauge", "容量信息，随扩容变化，不适合设阈值", null, true, null),
            new MetricMeta("mem_used_percent", "内存使用率", "memory", "%", "area", null, "high", null, null),
            new MetricMeta("mem_used_bytes", "已用内存", "memory", "B", "line", null, "high", null, null),
            new MetricMeta("mem_total_bytes", "总内存", "memory", "B", "line", "容量信息", null, true, null),
            new MetricMeta("mem_available_bytes", "可用内存", "memory", "B", "line", "包含可回收的缓存，比「已用」更接近真实余量", "low", null, null),
            new MetricMeta("swap_used_percent", "Swap 使用率", "memory", "%", "area", "Swap 被大量使用通常意味着物理内存不足", "high", null, null),
            new MetricMeta("swap_used_bytes", "已用 Swap", "memory", "B", "line", null, "high", null, null),
            new MetricMeta("disk_used_percent", "磁盘使用率", "disk", "%", "area", "规则引擎对该指标做了真实磁盘汇总（非文件系统逐项取最大）", "high", null, null),
            new MetricMeta("disk_used", "已用磁盘", "disk", "B", "line", null, "high", null, null),
            new MetricMeta("disk_total", "磁盘总量", "disk", "B", "line", "容量信息", null, true, null),
            new MetricMeta("disk_read_rate", "磁盘读速率", "disk", "B/s", "line", null, "high", null, null),
            new MetricMeta("disk_write_rate", "磁盘写速率", "disk", "B/s", "line", null, "high", null, null),
            new MetricMeta("disk_read_iops", "磁盘读 IOPS", "disk", "次/s", "line", null, "high", null, null),
            new MetricMeta("disk_write_iops", "磁盘写 IOPS", "disk", "次/s", "line", null, "high", null, null),
            new MetricMeta("network_recv_rate", "网络接收速率", "network", "B/s", "line", "速率高低取决于业务，没有通用阈值；建议按带宽上限的百分比自行设定", null, null, null),
            new MetricMeta("network_sent_rate", "网络发送速率", "network", "B/s", "line", "速率高低取决于业务，没有通用阈值", null, null, null),
            new MetricMeta("network_recv_total", "网络累计接收", "network", "B", "line", "累计计数器，只能看增长速率", null, true, null),
            new MetricMeta("network_sent_total", "网络累计发送", "network", "B", "line", "累计计数器", null, true, null),
            new MetricMeta("network_drop_rate", "网络丢包速率", "network", "个/s", "line", "持续丢包是网络或网卡问题的直接证据", "high", null, null),
            new MetricMeta("tcp_retransmit_rate", "TCP 重传速率", "network", "个/s", "line", null, "high", null, null),
            new MetricMeta("load1", "负载(1m)", "load", "", "line", "阈值应参照 CPU 核数（例如核数的 2 倍）", "high", null, null),
            new MetricMeta("load5", "负载(5m)", "load", "", "line", null, "high", null, null),
            new MetricMeta("load15", "负载(15m)", "load", "", "line", null, "high", null, null),
            new MetricMeta("process_total", "进程数", "process", "个", "line", "进程数突增可能是 fork 风暴；正常水位因机器而异", null, null, null),
            new MetricMeta("proc_cpu", "进程 CPU 占用", "process", "%", "bar", "带进程标识维度（由服务端从上报的进程快照写入）", "high", null, null),
            new MetricMeta("proc_mem", "进程内存占用", "process", "B", "bar", "带进程标识维度", "high", null, null),
            new MetricMeta("redis_instance_up", "Redis 存活", "redis", "", "gauge", "1=存活、0=不可达；服务离线类规则按它判定", "low", null, null),
            new MetricMeta("redis_used_memory_percent", "内存使用率", "redis", "%", "area", "相对 maxmemory 的占用；未设置 maxmemory 时该值不可用", "high", null, null),
            new MetricMeta("redis_used_memory", "内存占用", "redis", "B", "line", null, "high", null, null),
            new MetricMeta("redis_maxmemory", "内存上限", "redis", "B", "gauge", "配置值", null, true, null),
            new MetricMeta("redis_used_memory_rss", "RSS 内存", "redis", "B", "line", null, "high", null, null),
            new MetricMeta("redis_used_memory_peak", "内存峰值", "redis", "B", "line", null, null, true, null),
            new MetricMeta("redis_memory_fragmentation_ratio", "内存碎片率", "redis", "", "line", "持续大于 1.5 说明碎片严重，重启或开启 activedefrag 可缓解", "high", null, null),
            new MetricMeta("redis_connected_clients", "已连接客户端", "redis", "个", "line", null, "high", null, null),
            new MetricMeta("redis_maxclients", "连接数上限", "redis", "个", "gauge", "配置值", null, true, null),
            new MetricMeta("redis_blocked_clients", "阻塞客户端", "redis", "个", "line", "阻塞数持续不为 0 通常意味着慢命令或大 key", "high", null, null),
            new MetricMeta("redis_rejected_connections", "累计被拒连接", "redis", "个", "line", "累计计数器，但任何增长都说明触过 maxclients，适合用「变化」语义关注", "high", null, null),
            new MetricMeta("redis_ops_per_sec", "QPS", "redis", "次/s", "line", "速率高低取决于业务，无通用阈值", null, null, null),
            new MetricMeta("redis_total_commands_processed", "累计命令数", "redis", "个", "line", "累计计数器", null, true, null),
            new MetricMeta("redis_total_connections_received", "累计连接数", "redis", "个", "line", "累计计数器", null, true, null),
            new MetricMeta("redis_keys", "键总数", "redis", "个", "line", null, "high", null, null),
            new MetricMeta("redis_hit_rate", "命中率", "redis", "%", "area", "低于 80% 通常意味着缓存设计或容量问题", "low", null, null),
            new MetricMeta("redis_evicted_keys", "累计淘汰键", "redis", "个", "line", "增长说明内存已达上限并开始丢数据", "high", null, null),
            new MetricMeta("redis_expired_keys", "累计过期键", "redis", "个", "line", null, null, true, null),
            new MetricMeta("redis_cmd_latency_ms", "命令延迟", "redis", "ms", "line", null, "high", null, null),
            new MetricMeta("redis_uptime_in_seconds", "运行时长", "redis", "s", "line", "重启会归零；用「变化率」看重启比设阈值更合适", null, true, null),
            new MetricMeta("redis_net_input_bytes", "网络输入", "redis", "B", "line", null, null, true, null),
            new MetricMeta("redis_net_output_bytes", "网络输出", "redis", "B", "line", null, null, true, null),
            new MetricMeta("redis_connected_slaves", "从节点数", "redis", "个", "gauge", "主库上该值为 0 而配置了复制，说明从库掉线", "low", null, null),
            new MetricMeta("redis_replication_offset", "复制偏移量", "redis", "", "line", null, null, true, null),
            new MetricMeta("redis_replication_lag", "复制延迟", "redis", "s", "line", null, "high", null, null),
            new MetricMeta("redis_sentinel_masters", "Sentinel 监控主库数", "redis", "个", "gauge", null, null, true, null),
            new MetricMeta("redis_sentinel_slaves", "Sentinel 监控从库数", "redis", "个", "gauge", null, "low", null, null),
            new MetricMeta("redis_sentinel_sentinels", "Sentinel 节点数", "redis", "个", "gauge", null, "low", null, null),
            new MetricMeta("redis_sentinel_tilt", "Sentinel tilt 模式(1=异常)", "redis", "", "gauge", null, "high", null, null),
            new MetricMeta("redis_cluster_state", "集群状态(1=ok)", "redis", "", "gauge", null, "low", null, null),
            new MetricMeta("redis_cluster_slots_assigned", "已分配槽位", "redis", "个", "gauge", null, "low", null, null),
            new MetricMeta("redis_cluster_slots_ok", "正常槽位", "redis", "个", "gauge", null, "low", null, null),
            new MetricMeta("redis_cluster_slots_fail", "故障槽位", "redis", "个", "gauge", null, "high", null, null),
            new MetricMeta("redis_cluster_known_nodes", "集群已知节点", "redis", "个", "gauge", null, "low", null, null),
            new MetricMeta("redis_cluster_size", "集群主节点数", "redis", "个", "gauge", null, null, true, null),
            new MetricMeta("redis_cluster_slot_range", "槽位区间", "redis", "", "gauge", "名字带区间维度（由采集器拼出），用于核对槽位覆盖", null, true, true),
            new MetricMeta("redis_rdb_last_bgsave_status", "RDB 落盘状态(1=ok)", "redis", "", "gauge", "0 说明最近一次 bgsave 失败（磁盘满/fork 失败），宕机后数据丢失窗口取决于它", "low", null, null),
            new MetricMeta("redis_rdb_changes_since_last_save", "未落盘变更数", "redis", "个", "line", "自上次 RDB 落盘以来累积的写操作数，越大宕机丢得越多", "high", null, null),
            new MetricMeta("redis_rdb_last_save_time", "上次 RDB 落盘时间", "redis", "s", "line", "epoch 秒，与当前时间差即未落盘时长", null, true, null),
            new MetricMeta("redis_aof_enabled", "AOF 开关(1=启用)", "redis", "", "gauge", null, null, true, null),
            new MetricMeta("redis_aof_last_write_status", "AOF 写入状态(1=ok)", "redis", "", "gauge", "0 说明 AOF 落盘失败，未启用 AOF 时恒为 1", "low", null, null),
            new MetricMeta("mysql_instance_up", "MySQL 存活", "mysql", "", "gauge", null, "low", null, null),
            new MetricMeta("mysql_threads_connected", "当前连接数", "mysql", "个", "line", "配合 mysql_max_connections 使用（例如达到上限的 80%）", "high", null, null),
            new MetricMeta("mysql_threads_running", "运行中线程", "mysql", "个", "line", "持续偏高通常意味着慢 SQL 堆积", "high", null, null),
            new MetricMeta("mysql_max_connections", "连接数上限", "mysql", "个", "gauge", "配置值", null, true, null),
            new MetricMeta("mysql_connection_errors_total", "累计连接错误", "mysql", "个", "line", "增长说明客户端被拒（连接数打满或认证失败）", "high", null, null),
            new MetricMeta("mysql_queries_per_sec", "QPS", "mysql", "次/s", "line", "无通用阈值", null, null, null),
            new MetricMeta("mysql_slow_queries", "慢查询数", "mysql", "个", "line", "累计值；按窗口增量关注比绝对值更有意义", "high", null, null),
            new MetricMeta("mysql_query_latency_ms", "查询延迟", "mysql", "ms", "line", null, "high", null, null),
            new MetricMeta("mysql_innodb_buffer_pool_hit_rate", "缓冲池命中率", "mysql", "%", "area", "低于 95% 通常意味着缓冲池过小", "low", null, null),
            new MetricMeta("mysql_innodb_buffer_pool_size", "缓冲池大小", "mysql", "B", "gauge", "配置值", null, true, null),
            new MetricMeta("mysql_innodb_row_lock_waits", "行锁等待", "mysql", "次", "line", null, "high", null, null),
            new MetricMeta("mysql_innodb_deadlocks", "死锁次数", "mysql", "次", "line", "任何增长都值得看一眼", "high", null, null),
            new MetricMeta("mysql_seconds_behind_master", "主从延迟", "mysql", "s", "line", null, "high", null, null),
            new MetricMeta("mysql_slave_io_running", "从库 IO 线程(1=运行)", "mysql", "", "gauge", null, "low", null, null),
            new MetricMeta("mysql_slave_sql_running", "从库 SQL 线程(1=运行)", "mysql", "", "gauge", null, "low", null, null),
            new MetricMeta("mysql_created_tmp_disk_tables", "磁盘临时表", "mysql", "个", "line", "增长说明存在无法用内存临时表完成的排序/分组", "high", null, null),
            new MetricMeta("mysql_bytes_received", "累计接收字节", "mysql", "B", "line", null, null, true, null),
            new MetricMeta("mysql_bytes_sent", "累计发送字节", "mysql", "B", "line", null, null, true, null),
            new MetricMeta("mysql_com_commit", "累计提交", "mysql", "次", "line", null, null, true, null),
            new MetricMeta("mysql_com_rollback", "累计回滚", "mysql", "次", "line", null, "high", null, null),
            new MetricMeta("mysql_innodb_rows_read", "累计读取行", "mysql", "行", "line", null, null, true, null),
            new MetricMeta("mysql_innodb_rows_inserted", "累计插入行", "mysql", "行", "line", null, null, true, null),
            new MetricMeta("mysql_innodb_rows_updated", "累计更新行", "mysql", "行", "line", null, null, true, null),
            new MetricMeta("mysql_innodb_rows_deleted", "累计删除行", "mysql", "行", "line", null, null, true, null),
            new MetricMeta("mysql_uptime", "运行时长", "mysql", "s", "line", "重启会归零", null, true, null),
            new MetricMeta("mysql_gr_single_primary_mode", "GR 单主模式(1=单主)", "mysql", "", "gauge", "集群健康判定的辅助指标，单独设阈值意义不大", null, true, null),
            new MetricMeta("mysql_gr_view_size", "GR 组视图成员数", "mysql", "个", "gauge", "成员数减少说明节点掉出集群", "low", null, null),
            new MetricMeta("mysql_gr_view_member", "GR 成员状态(1=ONLINE)", "mysql", "", "gauge", null, "low", null, null),
            new MetricMeta("mysql_opened_tables", "累计打开表", "mysql", "次", "line", "持续增长说明 table_open_cache 太小，每次查询都要重新打开表文件", "high", null, null),
            new MetricMeta("mysql_innodb_log_waits", "InnoDB 日志等待", "mysql", "次", "line", "非零增长说明 redo log 过小或刷盘跟不上写入", "high", null, null),
            new MetricMeta("postgres_instance_up", "PostgreSQL 存活", "postgres", "", "gauge", null, "low", null, null),
            new MetricMeta("postgres_numbackends", "连接数", "postgres", "个", "line", null, "high", null, null),
            new MetricMeta("postgres_active_connections", "活跃连接", "postgres", "个", "line", null, "high", null, null),
            new MetricMeta("postgres_max_connections", "连接数上限", "postgres", "个", "gauge", "配置值", null, true, null),
            new MetricMeta("postgres_cache_hit_ratio", "缓存命中率", "postgres", "%", "area", null, "low", null, null),
            new MetricMeta("postgres_deadlocks", "死锁次数", "postgres", "次", "line", null, "high", null, null),
            new MetricMeta("postgres_replication_lag_bytes", "复制延迟(字节)", "postgres", "B", "line", null, "high", null, null),
            new MetricMeta("postgres_query_latency_ms", "查询延迟", "postgres", "ms", "line", null, "high", null, null),
            new MetricMeta("postgres_database_size_bytes", "数据库大小", "postgres", "B", "line", null, "high", null, null),
            new MetricMeta("postgres_blks_read", "累计磁盘块读", "postgres", "块", "line", null, null, true, null),
            new MetricMeta("postgres_blks_hit", "累计内存块命中", "postgres", "块", "line", null, null, true, null),
            new MetricMeta("postgres_tup_fetched", "累计取回行", "postgres", "行", "line", null, null, true, null),
            new MetricMeta("postgres_tup_inserted", "累计插入行", "postgres", "行", "line", null, null, true, null),
            new MetricMeta("postgres_tup_updated", "累计更新行", "postgres", "行", "line", null, null, true, null),
            new MetricMeta("postgres_tup_deleted", "累计删除行", "postgres", "行", "line", null, null, true, null),
            new MetricMeta("postgres_tup_returned", "累计返回行", "postgres", "行", "line", null, null, true, null),
            new MetricMeta("postgres_xact_commit", "累计提交事务", "postgres", "次", "line", null, null, true, null),
            new MetricMeta("postgres_xact_rollback", "累计回滚事务", "postgres", "次", "line", null, "high", null, null),
            new MetricMeta("postgres_uptime_seconds", "运行时长", "postgres", "s", "line", null, null, true, null),
            new MetricMeta("postgres_longest_transaction_seconds", "最长事务时长", "postgres", "s", "line", "长事务会顶住 vacuum、行锁与连接池，是 PG 生产环境最高频的问题来源", "high", null, null),
            new MetricMeta("postgres_idle_in_transaction", "idle in transaction 连接", "postgres", "个", "line", "事务开着的空闲连接，同样阻塞 vacuum 并占住连接", "high", null, null),
            new MetricMeta("postgres_dead_tuples", "死元组数(当前库)", "postgres", "行", "line", "表膨胀的直接来源，持续上涨说明 vacuum 跟不上", "high", null, null),
            new MetricMeta("postgres_replication_slot_lag_bytes", "复制槽 WAL 滞后", "postgres", "B", "line", "失效的复制槽永不推进会导致 WAL 无限堆积直至磁盘打满", "high", null, null),
            new MetricMeta("nginx_instance_up", "Nginx 存活", "nginx", "", "gauge", null, "low", null, null),
            new MetricMeta("nginx_active_connections", "活跃连接", "nginx", "个", "line", null, "high", null, null),
            new MetricMeta("nginx_connection_drop_rate", "连接丢弃速率", "nginx", "个/s", "line", "accepts-handled 的增长，说明连接被丢弃（backlog 打满）", "high", null, null),
            new MetricMeta("nginx_requests", "累计请求数", "nginx", "个", "line", "累计计数器", null, true, null),
            new MetricMeta("nginx_accepts", "累计接受连接", "nginx", "个", "line", null, null, true, null),
            new MetricMeta("nginx_handled", "累计处理连接", "nginx", "个", "line", null, null, true, null),
            new MetricMeta("nginx_reading", "正在读请求头", "nginx", "个", "line", null, "high", null, null),
            new MetricMeta("nginx_writing", "正在写响应", "nginx", "个", "line", null, "high", null, null),
            new MetricMeta("nginx_waiting", "空闲连接(keepalive)", "nginx", "个", "line", null, null, true, null),
            new MetricMeta("nginx_access_requests_rate", "访问日志请求速率", "nginx", "次/s", "line", "来自访问日志解析（需开启 nginx 访问日志采集）", null, null, true),
            new MetricMeta("nginx_access_requests", "累计请求数(访问日志)", "nginx", "个", "line", null, null, true, null),
            new MetricMeta("nginx_access_requests_by_status", "按状态码分类请求数", "nginx", "个", "bar", "带状态码维度；5xx 增长是服务端故障的第一信号", "high", null, true),
            new MetricMeta("nginx_access_avg_latency", "平均响应时间(访问日志)", "nginx", "ms", "line", null, "high", null, null),
            new MetricMeta("nginx_access_bytes", "累计响应字节", "nginx", "B", "line", null, null, true, null),
            new MetricMeta("nginx_access_bytes_rate", "响应字节速率", "nginx", "B/s", "line", null, null, null, null),
            new MetricMeta("kafka_instance_up", "Kafka 存活", "kafka", "", "gauge", null, "low", null, null),
            new MetricMeta("kafka_broker_count", "Broker 数", "kafka", "个", "gauge", null, "low", null, null),
            new MetricMeta("kafka_active_controller_count", "Active Controller 数", "kafka", "个", "gauge", "正常恒为 1；大于 1 是脑裂征兆", null, null, null),
            new MetricMeta("kafka_under_replicated_partitions", "副本不足分区数", "kafka", "个", "bar", "持续大于 0 说明有 Broker 掉线或磁盘故障", "high", null, null),
            new MetricMeta("kafka_offline_partitions", "离线分区数", "kafka", "个", "bar", "任何非 0 都意味着分区不可用", "high", null, null),
            new MetricMeta("kafka_consumer_lag_max", "消费积压(最大分组)", "kafka", "条", "line", "取所有消费组里的最大值，最贴近「业务是否在堆积」", "high", null, null),
            new MetricMeta("kafka_consumer_lag", "消费积压(按分组)", "kafka", "条", "line", "带消费组维度；告警引擎按指标名取样本、不做标签筛选，建议用 kafka_consumer_lag_max", "high", null, null),
            new MetricMeta("kafka_consumer_group_count", "消费组数", "kafka", "个", "gauge", null, null, true, null),
            new MetricMeta("kafka_topic_count", "Topic 数", "kafka", "个", "gauge", null, null, true, null),
            new MetricMeta("kafka_partition_count", "分区数", "kafka", "个", "gauge", null, null, true, null),
            new MetricMeta("es_instance_up", "Elasticsearch 存活", "elasticsearch", "", "gauge", null, "low", null, null),
            new MetricMeta("es_cluster_status", "集群健康(0=green/1=yellow/2=red)", "elasticsearch", "", "gauge", "yellow 表示副本未分配（不丢数据但无冗余），red 表示主分片缺失（数据不可用）", "high", null, null),
            new MetricMeta("es_unassigned_shards", "未分配分片", "elasticsearch", "个", "bar", "yellow/red 的直接原因，持续不为 0 需查磁盘水位与分片分配策略", "high", null, null),
            new MetricMeta("es_nodes", "节点数", "elasticsearch", "个", "gauge", null, "low", null, null),
            new MetricMeta("es_data_nodes", "数据节点数", "elasticsearch", "个", "gauge", null, "low", null, null),
            new MetricMeta("es_active_shards", "活跃分片", "elasticsearch", "个", "gauge", null, null, true, null),
            new MetricMeta("es_primary_shards", "主分片数", "elasticsearch", "个", "gauge", null, null, true, null),
            new MetricMeta("es_jvm_heap_used_percent", "JVM 堆使用率(最大节点)", "elasticsearch", "%", "area", "超过 85% 通常伴随 GC 抖动与熔断风险，是 ES 最常见的生产故障前兆", "high", null, null),
            new MetricMeta("es_thread_pool_rejected_total", "线程池拒绝(累计)", "elasticsearch", "次", "line", "累计计数器（节点重启归零）；增长说明写入/搜索请求被拒，客户端会收到 429/503", "high", null, null),
            new MetricMeta("es_breakers_tripped_total", "熔断器触发(累计)", "elasticsearch", "次", "line", "熔断触发时对应请求直接失败（circuit_breaking_exception）", "high", null, null),
            new MetricMeta("es_pending_tasks", "待处理管理任务", "elasticsearch", "个", "gauge", "长期堆积说明元数据操作（建索引/映射变更）卡住", "high", null, null),
            new MetricMeta("clickhouse_instance_up", "ClickHouse 存活", "clickhouse", "", "gauge", null, "low", null, null),
            new MetricMeta("clickhouse_queries_running", "运行中查询", "clickhouse", "个", "line", null, "high", null, null),
            new MetricMeta("clickhouse_merges_running", "运行中合并", "clickhouse", "个", "line", "持续偏高说明写入过快或分区设计不合理", "high", null, null),
            new MetricMeta("clickhouse_http_connections", "HTTP 连接数", "clickhouse", "个", "line", null, "high", null, null),
            new MetricMeta("clickhouse_tcp_connections", "TCP 连接数", "clickhouse", "个", "line", null, "high", null, null),
            new MetricMeta("clickhouse_uptime_seconds", "运行时长", "clickhouse", "s", "line", null, null, true, null),
            new MetricMeta("clickhouse_active_parts", "活跃 parts 数", "clickhouse", "个", "line", "超过 max_parts_in_total（默认 10 万）该表直接拒绝写入，写入过频或分区粒度过细所致", "high", null, null),
            new MetricMeta("clickhouse_replica_delay_seconds", "副本延迟", "clickhouse", "s", "line", "仅 Replicated 系列表有数据；单机部署恒为 0", "high", null, null),
            new MetricMeta("nacos_instance_up", "Nacos 存活", "nacos", "", "gauge", null, "low", null, null),
            new MetricMeta("nacos_long_connection", "客户端长连接", "nacos", "个", "line", null, "high", null, null),
            new MetricMeta("nacos_config_count", "配置数", "nacos", "个", "gauge", null, null, true, null),
            new MetricMeta("nacos_naming_service_count", "服务数", "nacos", "个", "gauge", null, null, true, null),
            new MetricMeta("nacos_subscriber_count", "订阅者数", "nacos", "个", "gauge", null, null, true, null),
            new MetricMeta("nacos_jvm_heap_used_bytes", "JVM 堆占用", "nacos", "B", "line", null, "high", null, null),
            new MetricMeta("nacos_jvm_heap_max_bytes", "JVM 堆上限", "nacos", "B", "gauge", null, null, true, null),
            new MetricMeta("nacos_jvm_heap_used_percent", "JVM 堆使用率", "nacos", "%", "area", "持续超过 85% 会引发频繁 Full GC，注册中心整体变慢", "high", null, null),
            new MetricMeta("nacos_jvm_threads_live", "JVM 线程数", "nacos", "个", "line", null, null, true, null),
            new MetricMeta("zookeeper_instance_up", "ZooKeeper 存活", "zookeeper", "", "gauge", null, "low", null, null),
            new MetricMeta("zookeeper_avg_latency", "平均延迟", "zookeeper", "ms", "line", null, "high", null, null),
            new MetricMeta("zookeeper_outstanding_requests", "排队请求数", "zookeeper", "个", "line", "持续排队说明请求处理跟不上", "high", null, null),
            new MetricMeta("zookeeper_alive_connections", "活跃连接数", "zookeeper", "个", "line", null, "high", null, null),
            new MetricMeta("zookeeper_znode_count", "Znode 数", "zookeeper", "个", "line", null, null, true, null),
            new MetricMeta("zookeeper_followers", "Follower 数", "zookeeper", "个", "gauge", null, "low", null, null),
            new MetricMeta("zookeeper_synced_followers", "已同步 Follower 数", "zookeeper", "个", "gauge", "小于 Follower 数说明有节点在追数据", "low", null, null),
            new MetricMeta("rabbitmq_instance_up", "RabbitMQ 存活", "rabbitmq", "", "gauge", null, "low", null, null),
            new MetricMeta("rabbitmq_queue_messages", "队列消息积压", "rabbitmq", "条", "line", "积压持续增长说明消费者跟不上生产", "high", null, null),
            new MetricMeta("rabbitmq_queues", "队列数", "rabbitmq", "个", "gauge", null, null, true, null),
            new MetricMeta("rabbitmq_connections", "连接数", "rabbitmq", "个", "line", null, "high", null, null),
            new MetricMeta("rabbitmq_consumers", "消费者数", "rabbitmq", "个", "gauge", null, "low", null, null),
            new MetricMeta("rabbitmq_publishers", "生产者数", "rabbitmq", "个", "gauge", null, null, true, null),
            new MetricMeta("rabbitmq_fd_used", "已用文件描述符", "rabbitmq", "个", "line", "接近 ulimit 时会出现连接被拒", "high", null, null),
            new MetricMeta("rabbitmq_process_memory_bytes", "进程内存", "rabbitmq", "B", "line", null, "high", null, null),
            new MetricMeta("rabbitmq_queue_messages_ready", "待消费消息(ready)", "rabbitmq", "条", "line", "消费者处理能力不足的直接表现", "high", null, null),
            new MetricMeta("rabbitmq_queue_messages_unacked", "未确认消息(unacked)", "rabbitmq", "条", "line", "消费者处理缓慢或挂住时上涨——ready 与 unacked 的分化才是「消费者卡死」的信号，合计值看不出来", "high", null, null),
            new MetricMeta("rabbitmq_alarms_memory_used_watermark", "内存告警(1=触发)", "rabbitmq", "", "gauge", "触发后 broker 会阻塞生产者", "high", null, null),
            new MetricMeta("rabbitmq_alarms_free_disk_space_watermark", "磁盘告警(1=触发)", "rabbitmq", "", "gauge", "触发后 broker 会阻塞生产者", "high", null, null),
            new MetricMeta("rabbitmq_alarms_file_descriptor_limit", "文件描述符告警(1=触发)", "rabbitmq", "", "gauge", "触发后拒绝新连接", "high", null, null),
            new MetricMeta("docker_container_up", "容器存活", "docker", "", "gauge", null, "low", null, null),
            new MetricMeta("docker_containers_total", "容器总数", "docker", "个", "gauge", null, null, true, null),
            new MetricMeta("docker_containers_running", "运行中容器", "docker", "个", "gauge", null, "low", null, null),
            new MetricMeta("docker_containers_stopped", "已停止容器", "docker", "个", "gauge", null, null, null, null),
            new MetricMeta("docker_containers_paused", "已暂停容器", "docker", "个", "gauge", null, null, null, null),
            new MetricMeta("docker_container_cpu_percent", "容器 CPU 使用率", "docker", "%", "line", null, "high", null, null),
            new MetricMeta("docker_container_mem_percent", "容器内存使用率", "docker", "%", "line", null, "high", null, null),
            new MetricMeta("docker_container_mem_usage_bytes", "容器内存用量", "docker", "B", "line", null, "high", null, null),
            new MetricMeta("docker_container_mem_limit_bytes", "容器内存上限", "docker", "B", "gauge", null, null, true, null),
            new MetricMeta("docker_container_net_rx_bytes", "容器网络接收", "docker", "B", "line", null, null, true, null),
            new MetricMeta("docker_container_net_tx_bytes", "容器网络发送", "docker", "B", "line", null, null, true, null),
            new MetricMeta("docker_container_disk_read_bytes", "容器磁盘读", "docker", "B", "line", null, null, true, null),
            new MetricMeta("docker_container_disk_write_bytes", "容器磁盘写", "docker", "B", "line", null, null, true, null),
            new MetricMeta("docker_container_pids_current", "容器进程数", "docker", "个", "line", null, "high", null, null),
            new MetricMeta("docker_images_total", "镜像数", "docker", "个", "gauge", null, null, true, null),
            new MetricMeta("k8s_cluster_up", "Kubernetes 存活", "kubernetes", "", "gauge", null, "low", null, null),
            new MetricMeta("k8s_nodes_ready", "就绪节点数", "kubernetes", "个", "gauge", null, "low", null, null),
            new MetricMeta("k8s_nodes_total", "节点总数", "kubernetes", "个", "gauge", null, null, true, null),
            new MetricMeta("k8s_node_ready", "节点就绪状态(1=Ready)", "kubernetes", "", "gauge", null, "low", null, null),
            new MetricMeta("k8s_node_cpu_usage_cores", "节点 CPU 用量", "kubernetes", "核", "line", null, "high", null, null),
            new MetricMeta("k8s_node_mem_usage_bytes", "节点内存用量", "kubernetes", "B", "line", null, "high", null, null),
            new MetricMeta("k8s_pods_total", "Pod 总数", "kubernetes", "个", "gauge", null, null, true, null),
            new MetricMeta("k8s_pods_running", "运行中 Pod", "kubernetes", "个", "gauge", null, "low", null, null),
            new MetricMeta("k8s_pods_failed", "失败 Pod", "kubernetes", "个", "bar", null, "high", null, null),
            new MetricMeta("k8s_pods_pending", "Pending Pod", "kubernetes", "个", "bar", "长期 Pending 通常是资源不足或调度约束无法满足", "high", null, null),
            new MetricMeta("k8s_pods_succeeded", "已完成 Pod", "kubernetes", "个", "gauge", null, null, true, null),
            new MetricMeta("k8s_pod_phase", "Pod 阶段", "kubernetes", "", "gauge", "带 Pod 维度", null, null, true),
            new MetricMeta("k8s_deployments_total", "Deployment 数", "kubernetes", "个", "gauge", null, null, true, null),
            new MetricMeta("k8s_deployments_unhealthy", "异常 Deployment", "kubernetes", "个", "bar", "就绪副本数未达期望的 Deployment 数", "high", null, null),
            new MetricMeta("k8s_deployment_replicas_desired", "Deployment 期望副本", "kubernetes", "个", "line", null, null, true, null),
            new MetricMeta("k8s_deployment_replicas_ready", "Deployment 就绪副本", "kubernetes", "个", "line", null, "low", null, null),
            new MetricMeta("k8s_daemonsets_total", "DaemonSet 数", "kubernetes", "个", "gauge", null, null, true, null),
            new MetricMeta("k8s_daemonsets_unhealthy", "异常 DaemonSet", "kubernetes", "个", "bar", null, "high", null, null),
            new MetricMeta("k8s_daemonset_desired", "DaemonSet 期望副本", "kubernetes", "个", "line", null, null, true, null),
            new MetricMeta("k8s_daemonset_ready", "DaemonSet 就绪副本", "kubernetes", "个", "line", null, "low", null, null),
            new MetricMeta("k8s_statefulsets_total", "StatefulSet 数", "kubernetes", "个", "gauge", null, null, true, null),
            new MetricMeta("k8s_statefulsets_unhealthy", "异常 StatefulSet", "kubernetes", "个", "bar", null, "high", null, null),
            new MetricMeta("k8s_statefulset_replicas_desired", "StatefulSet 期望副本", "kubernetes", "个", "line", null, null, true, null),
            new MetricMeta("k8s_statefulset_replicas_ready", "StatefulSet 就绪副本", "kubernetes", "个", "line", null, "low", null, null),
            new MetricMeta("mongodb_up", "MongoDB 存活", "mongodb", "", "gauge", null, "low", null, null),
            new MetricMeta("mongodb_connections_current", "当前连接数", "mongodb", "个", "line", null, "high", null, null),
            new MetricMeta("mongodb_connections_available", "可用连接数", "mongodb", "个", "gauge", null, "low", null, null),
            new MetricMeta("mongodb_mem_resident_bytes", "常驻内存", "mongodb", "B", "line", null, "high", null, null),
            new MetricMeta("mongodb_mem_virtual_bytes", "虚拟内存", "mongodb", "B", "line", null, null, true, null),
            new MetricMeta("mongodb_repl_health", "副本集健康(1=正常)", "mongodb", "", "gauge", null, "low", null, null),
            new MetricMeta("mongodb_repl_lag", "副本延迟", "mongodb", "s", "line", null, "high", null, null),
            new MetricMeta("mongodb_repl_state", "副本角色(1=主)", "mongodb", "", "gauge", null, null, true, null),
            new MetricMeta("mongodb_opcounters_", "操作计数(按操作类型)", "mongodb", "次", "line", "名字由 mongodb_opcounters_ + 操作名拼成（insert/query/update/delete…），如 mongodb_opcounters_query", null, null, true),
            new MetricMeta("mongodb_db_dataSize_bytes", "库数据大小", "mongodb", "B", "line", null, "high", null, null),
            new MetricMeta("mongodb_db_storageSize_bytes", "库存储大小", "mongodb", "B", "line", null, "high", null, null),
            new MetricMeta("mongodb_db_indexSize_bytes", "库索引大小", "mongodb", "B", "line", null, "high", null, null),
            new MetricMeta("mongodb_db_indexes", "库索引数", "mongodb", "个", "gauge", null, null, true, null),
            new MetricMeta("mongodb_db_objects", "库对象数", "mongodb", "个", "gauge", null, null, true, null),
            new MetricMeta("mongodb_uptime_seconds", "运行时长", "mongodb", "s", "line", null, null, true, null),
            new MetricMeta("mongodb_version", "版本", "mongodb", "", "gauge", "信息类指标", null, true, null),
            new MetricMeta("mongodb_instance_version", "实例版本", "mongodb", "", "gauge", null, null, true, null),
            new MetricMeta("mongodb_tickets_available_reads", "可用读 tickets", "mongodb", "个", "line", "归零意味着整库所有读请求排队，是 Mongo「突然全慢」的最典型原因", "low", null, null),
            new MetricMeta("mongodb_tickets_available_writes", "可用写 tickets", "mongodb", "个", "line", "归零意味着整库所有写请求排队", "low", null, null),
            new MetricMeta("mongodb_wt_cache_used_bytes", "WiredTiger 缓存占用", "mongodb", "B", "line", null, "high", null, null),
            new MetricMeta("mongodb_wt_cache_max_bytes", "WiredTiger 缓存上限", "mongodb", "B", "gauge", null, null, true, null),
            new MetricMeta("mongodb_wt_cache_used_percent", "WiredTiger 缓存使用率", "mongodb", "%", "area", "逼近上限后读写延迟明显抖动，通常需要加大 wiredTigerCacheSizeGB", "high", null, null),
            new MetricMeta("mongodb_oplog_window_hours", "oplog 窗口(小时)", "mongodb", "h", "line", "窗口过小意味着从库追不上时会触发全量重同步", "low", null, null),
            new MetricMeta("rocketmq_instance_up", "RocketMQ 存活", "rocketmq", "", "gauge", null, "low", null, null),
            new MetricMeta("rocketmq_message_accumulation", "消息积压", "rocketmq", "条", "line", "积压持续增长说明消费跟不上", "high", null, null),
            new MetricMeta("rocketmq_consumer_lag", "消费延迟", "rocketmq", "条", "line", null, "high", null, null),
            new MetricMeta("rocketmq_broker_count", "Broker 数", "rocketmq", "个", "gauge", null, "low", null, null),
            new MetricMeta("rocketmq_producer_tps", "生产 TPS", "rocketmq", "次/s", "line", null, null, true, null),
            new MetricMeta("rocketmq_consumer_tps", "消费 TPS", "rocketmq", "次/s", "line", null, null, true, null),
            new MetricMeta("rocketmq_broker_tps", "Broker TPS", "rocketmq", "次/s", "line", null, null, true, null),
            new MetricMeta("rocketmq_topic_count", "Topic 数", "rocketmq", "个", "gauge", null, null, true, null),
            new MetricMeta("rocketmq_consumer_group_count", "消费组数", "rocketmq", "个", "gauge", null, null, true, null),
            new MetricMeta("rocketmq_uptime_seconds", "运行时长", "rocketmq", "s", "line", null, null, true, null),
            new MetricMeta("fastdfs_up", "FastDFS 存活", "fastdfs", "", "gauge", null, "low", null, null),
            new MetricMeta("fastdfs_storage_count", "Storage 节点数", "fastdfs", "个", "gauge", null, "low", null, null),
            new MetricMeta("fastdfs_storage_online_count", "在线 Storage", "fastdfs", "个", "line", null, "low", null, null),
            new MetricMeta("fastdfs_storage_offline_count", "离线 Storage", "fastdfs", "个", "line", null, "high", null, null),
            new MetricMeta("fastdfs_group_count", "Group 数", "fastdfs", "个", "gauge", null, null, true, null),
            new MetricMeta("fastdfs_total_space", "总空间", "fastdfs", "B", "line", null, null, true, null),
            new MetricMeta("fastdfs_free_space", "空闲空间", "fastdfs", "B", "line", null, "low", null, null),
            new MetricMeta("fastdfs_used_space", "已用空间", "fastdfs", "B", "line", null, "high", null, null),
            new MetricMeta("fastdfs_trunk_free_space", "Trunk 空闲空间", "fastdfs", "B", "line", null, "low", null, null),
            new MetricMeta("fastdfs_disk_read_bytes", "磁盘读字节", "fastdfs", "B", "line", null, null, true, null),
            new MetricMeta("fastdfs_disk_write_bytes", "磁盘写字节", "fastdfs", "B", "line", null, null, true, null),
            new MetricMeta("fastdfs_net_recv_bytes", "网络接收字节", "fastdfs", "B", "line", null, null, true, null),
            new MetricMeta("fastdfs_net_sent_bytes", "网络发送字节", "fastdfs", "B", "line", null, null, true, null),
            new MetricMeta("dial_test_up", "拨测成功率", "probe", "", "gauge", "1=拨测成功、0=失败。任务在「拨测」页维护，按任务维度上报", "low", null, null),
            new MetricMeta("dial_test_latency", "拨测延迟", "probe", "ms", "line", "端到端耗时（含 DNS 与 TLS 握手）", "high", null, null),
            new MetricMeta("dial_test_cert_expiry", "证书剩余天数", "probe", "天", "line", "仅 HTTPS 拨测产出。注意方向：越小越糟，阈值应配 `<`（如 < 15 天）——这条最常见的配错是设成 `>`，结果是规则永不触发", "low", null, null),
            new MetricMeta("port_up", "端口可达", "probe", "", "gauge", "Agent 侧 TCP 探测：1=可建立连接、0=不可达", "low", null, null),
            new MetricMeta("port_latency", "端口探测延迟", "probe", "ms", "line", null, "high", null, null),
            new MetricMeta("log_up", "日志采集可用(1=正常)", "log", "", "gauge", "该来源本轮所有路径都读得到才为 1；为 0 是「配了却没有数据」的第一现场信号", "low", null, null),
            new MetricMeta("log_lines_total", "日志读取行数(每轮)", "log", "行", "line", "每轮采集的增量而非累计值，因此阈值规则直接比较原始值即可，不要再套 rate/increase", "high", null, null),
            new MetricMeta("log_dropped_total", "日志丢弃行数", "log", "行", "line", "带 reason 维度（单轮上限、偏移异常等）。丢弃按正常结果处理——它会增长，但不该是常态", "high", null, null),
            new MetricMeta("log_<模式>_total", "日志模式匹配行数", "log", "行", "line", "名字由「来源 ID + 模式名」拼成：<来源>_log_<模式>_total，例如来源 applog、模式 err → applog_log_err_total。选了这个占位名请把 <模式> 替换成实际的模式名，否则规则查不到数据且不会报错", "high", null, true)
    );

    private static final Map<String, String> CATEGORY_TITLES = new LinkedHashMap<>();

    static {
        CATEGORY_TITLES.put("cpu", "CPU");
        CATEGORY_TITLES.put("disk", "磁盘");
        CATEGORY_TITLES.put("docker", "Docker");
        CATEGORY_TITLES.put("elasticsearch", "Elasticsearch");
        CATEGORY_TITLES.put("fastdfs", "FastDFS");
        CATEGORY_TITLES.put("host", "主机总览");
        CATEGORY_TITLES.put("kafka", "Kafka");
        CATEGORY_TITLES.put("kubernetes", "Kubernetes");
        CATEGORY_TITLES.put("load", "系统负载");
        CATEGORY_TITLES.put("log", "集中日志");
        CATEGORY_TITLES.put("memory", "内存");
        CATEGORY_TITLES.put("mongodb", "MongoDB");
        CATEGORY_TITLES.put("mysql", "MySQL");
        CATEGORY_TITLES.put("nacos", "Nacos");
        CATEGORY_TITLES.put("network", "网络");
        CATEGORY_TITLES.put("nginx", "Nginx");
        CATEGORY_TITLES.put("postgres", "PostgreSQL");
        CATEGORY_TITLES.put("probe", "拨测与证书");
        CATEGORY_TITLES.put("process", "进程");
        CATEGORY_TITLES.put("rabbitmq", "RabbitMQ");
        CATEGORY_TITLES.put("redis", "Redis");
        CATEGORY_TITLES.put("rocketmq", "RocketMQ");
        CATEGORY_TITLES.put("security", "安全基线");
        CATEGORY_TITLES.put("zookeeper", "ZooKeeper");
        CATEGORY_TITLES.put("clickhouse", "ClickHouse");
    }

    /** 工具类不允许实例化。 */
    private MetricCatalog() {
    }

    /** 返回全部指标元数据（只读列表）。 */
    public static List<MetricMeta> all() {
        return ALL;
    }

    /** 按指标名精确查找元数据；不存在返回 null。 */
    public static MetricMeta find(String name) {
        for (MetricMeta m : ALL) {
            if (m.name().equals(name)) {
                return m;
            }
        }
        return null;
    }

    /** 按分类分组；分类按 key 排序（Go 序列化 map 时同样按 key 排序）。 */
    public static Map<String, List<MetricMeta>> listByCategory() {
        Map<String, List<MetricMeta>> out = new TreeMap<>();
        for (MetricMeta m : ALL) {
            out.computeIfAbsent(m.category(), k -> new ArrayList<>()).add(m);
        }
        return out;
    }

    /** 返回按字典序排序的分类 key 列表。 */
    public static List<String> sortedCategories() {
        return new ArrayList<>(listByCategory().keySet());
    }

    /** 告警指标选择器：带中文分类名，不可告警的指标稳定排到组内最后。 */
    public static List<CategoryView> alertCatalog() {
        List<CategoryView> out = new ArrayList<>();
        for (Map.Entry<String, List<MetricMeta>> e : listByCategory().entrySet()) {
            List<MetricMeta> alertable = new ArrayList<>();
            List<MetricMeta> rest = new ArrayList<>();
            for (MetricMeta m : e.getValue()) {
                (Boolean.TRUE.equals(m.noAlert()) ? rest : alertable).add(m);
            }
            alertable.addAll(rest);
            out.add(new CategoryView(e.getKey(), categoryTitle(e.getKey()), List.copyOf(alertable)));
        }
        return out;
    }

    /** 返回分类中文名；未登记的分类回退为 key 本身。 */
    public static String categoryTitle(String key) {
        return CATEGORY_TITLES.getOrDefault(key, key);
    }
}
