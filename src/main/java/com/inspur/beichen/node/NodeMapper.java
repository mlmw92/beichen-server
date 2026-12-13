package com.inspur.beichen.node;

import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface NodeMapper {

    @Select("SELECT hostname, mode, display_name AS displayName, ip, os, arch, " +
            "group_name AS groupName, labels AS labelsJson, version, " +
            "host_info AS hostInfoJson, log_sources AS logSourcesJson, status, " +
            "last_seen AS lastSeen, created_at AS createdAt FROM nodes")
    List<MyBatisNodeStore.NodeRow> loadRows();

    @Insert("""
            INSERT INTO nodes(hostname, mode, display_name, ip, os, arch, group_name,
                              labels, version, host_info, log_sources, status, last_seen, created_at, updated_at)
            VALUES(#{hostname}, #{mode}, #{displayName}, #{ip}, #{os}, #{arch}, #{groupName},
                   #{labelsJson}, #{version}, #{hostInfoJson}, #{logSourcesJson}, #{status},
                   #{lastSeen}, #{createdAt}, #{updatedAt})
            ON DUPLICATE KEY UPDATE
              mode=VALUES(mode), ip=VALUES(ip), os=VALUES(os), arch=VALUES(arch),
              group_name=VALUES(group_name), labels=VALUES(labels), version=VALUES(version),
              host_info=VALUES(host_info), log_sources=VALUES(log_sources),
              status=VALUES(status), last_seen=GREATEST(last_seen, VALUES(last_seen)),
              updated_at=VALUES(updated_at)
            """)
    void upsertRaw(MyBatisNodeStore.NodeRow row);

    @Update("UPDATE nodes SET status=#{status}, last_seen=GREATEST(last_seen, #{lastSeen}), " +
            "updated_at=#{updatedAt} WHERE hostname=#{hostname}")
    void heartbeat(@Param("hostname") String hostname, @Param("status") String status,
                   @Param("lastSeen") long lastSeen, @Param("updatedAt") long updatedAt);

    @Delete("DELETE FROM nodes WHERE hostname=#{hostname}")
    void delete(@Param("hostname") String hostname);
}
