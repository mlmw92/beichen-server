package com.inspur.beichen.ingest;

import java.math.BigInteger;

public class ProcessStat {
    public int pid;
    public String name;
    public double cpu;
    public double mem;
    public BigInteger memBytes;
    public String status;
    public int numThreads;
    public BigInteger fds;
    public BigInteger readBytes;
    public BigInteger writeBytes;
    public BigInteger netRead;
    public BigInteger netWrite;
    public String cmdline;
    public String username;
    public long createTime;
}
