package com.inspur.beichen.ingest;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigInteger;
import java.util.List;
import java.util.Objects;

@JsonIgnoreProperties(ignoreUnknown = true)
public class HostInfo {
    public String cpuModel;
    public int cpuCores;
    public BigInteger memoryTotal;
    public BigInteger diskTotal;
    public BigInteger diskUsed;
    public List<DiskStat> disks;
    public long bootTime;
    public List<OnlineUser> onlineUsers;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DiskStat {
        public String mountpoint;
        public String device;
        public String fstype;
        public BigInteger total;
        public BigInteger used;
        public BigInteger free;
        public double usedPercent;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OnlineUser {
        public String user;
        public String terminal;
        public String from;
        public String loginAt;
    }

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

    @Override
    public int hashCode() {
        return Objects.hash(cpuModel, cpuCores, memoryTotal, diskTotal, diskUsed,
                disks, bootTime, onlineUsers);
    }
}
