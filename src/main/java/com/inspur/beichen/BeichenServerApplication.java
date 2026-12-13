package com.inspur.beichen;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class BeichenServerApplication {
    public static void main(String[] args) {
        SpringApplication.run(BeichenServerApplication.class, args);
    }
}
