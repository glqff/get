package com.get;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** GET —— Chat BI 平台后端（用户/权限/空间、业务 CRUD、调度、执行记录入库） */
@SpringBootApplication
@EnableScheduling
@ConfigurationPropertiesScan
@MapperScan(basePackages = "com.get", annotationClass = org.apache.ibatis.annotations.Mapper.class)
public class GetApplication {
    public static void main(String[] args) {
        SpringApplication.run(GetApplication.class, args);
    }
}
