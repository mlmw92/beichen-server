package com.inspur.beichen.ingest;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigInteger;
import java.util.List;
import java.util.Objects;

/** 主机静态/基础信息：CPU、内存、磁盘、启动时间与在线用户，由 Agent 上报。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class HostInfo {
    /** CPU 型号。 */
    public String cpuModel;
    /** CPU 核数。 */
    public int cpuCores;
    /** 物理内存总量（字节）。 */
    public BigInteger memoryTotal;
    /** 磁盘总量（字节）。 */
    public BigInteger diskTotal;
    /** 磁盘已用量（字节）。 */
    public BigInteger diskUsed;
    /** 各挂载点磁盘明细。 */
    public List<DiskStat> disks;
    /** 系统启动时间（秒级时间戳）。 */
    public long bootTime;
    /** 当前在线用户列表。 */
    public List<OnlineUser> onlineUsers;

    /** 单个挂载点的磁盘统计。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DiskStat {
        /** 挂载点。 */
        public String mountpoint;
        /** 设备名。 */
        public String device;
        /** 文件系统类型。 */
        public String fstype;
        /** 总容量（字节）。 */
        public BigInteger total;
        /** 已用（字节）。 */
        public BigInteger used;
        /** 可用（字节）。 */
        public BigInteger free;
        /** 使用率百分比。 */
        public double usedPercent;
    }

    /** 在线登录用户。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OnlineUser {
        /** 用户名。 */
        public String user;
        /** 终端名。 */
        public String terminal;
        /** 来源地址。 */
        public String from;
        /** 登录时间。 */
        public String loginAt;
    }

    /** 按全部字段比较，用于判断节点基础信息是否变化。 */
    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof HostInfo other)) return false;
        return cpuCores == other.cpuCores
                && bootTime == other.bootTime
                && Objects.equals(cpuModel, other.cpuModel)
                && Objects.equals(memoryTotal, other.memoryTotal)
                && Objects.equals(diskTotal, other.diskTotal)
                && Objects.equals(diskUsed, other.diskUsed)
                && Objects.equals(disks, other.disks)
                && Objects.equals(onlineUsers, other.onlineUsers);
    }

    /** 与 equals 一致的哈希。 */
    @Override
    public int hashCode() {
        return Objects.hash(cpuModel, cpuCores, memoryTotal, diskTotal, diskUsed,
                disks, bootTime, onlineUsers);
    }
}
