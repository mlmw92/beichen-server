package com.inspur.beichen;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 北辰 Server 启动入口；开启定时任务用于告警评估、心跳刷新、拨测与巡检调度。 */
@SpringBootApplication
@EnableScheduling
public class BeichenServerApplication {
    /** 启动 Spring Boot 应用。 */
    public static void main(String[] args) {
        SpringApplication.run(BeichenServerApplication.class, args);
    }
}
