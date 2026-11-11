package com.trademall;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@MapperScan("com.trademall.**.mapper")
@SpringBootApplication
@EnableScheduling
public class TradeMallApplication {

    public static void main(String[] args) {
        SpringApplication.run(TradeMallApplication.class, args);
    }
}
