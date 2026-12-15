package com.inspur.beichen.ingest;

import java.math.BigInteger;

/** 进程快照统计（Agent 上报，用于进程列表与 proc_cpu/proc_mem 指标）。 */
public class ProcessStat {
    /** 进程 ID。 */
    public int pid;
    /** 进程名。 */
    public String name;
    /** CPU 使用率（%）。 */
    public double cpu;
    /** 内存使用率（%）。 */
    public double mem;
    /** 内存占用（字节）。 */
    public BigInteger memBytes;
    /** 进程状态。 */
    public String status;
    /** 线程数。 */
    public int numThreads;
    /** 打开文件描述符数。 */
    public BigInteger fds;
    /** 累计读字节。 */
    public BigInteger readBytes;
    /** 累计写字节。 */
    public BigInteger writeBytes;
    /** 累计网络读字节。 */
    public BigInteger netRead;
    /** 累计网络写字节。 */
    public BigInteger netWrite;
    /** 完整命令行。 */
    public String cmdline;
    /** 运行用户。 */
    public String username;
    /** 进程创建时间（毫秒时间戳）。 */
    public long createTime;
}
