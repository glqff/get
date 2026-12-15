package com.get.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import org.apache.ibatis.reflection.MetaObject;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.LocalDateTime;

/** MyBatis-Plus：分页插件 + updatedAt 自动维护（独立于 WebConfig，避免与鉴权拦截器形成循环依赖） */
@Configuration
public class MybatisConfig {

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor i = new MybatisPlusInterceptor();
        PaginationInnerInterceptor p = new PaginationInnerInterceptor(DbType.MYSQL);
        p.setMaxLimit(500L);
        i.addInnerInterceptor(p);
        return i;
    }

    /**
     * 实体从库里读出后 updatedAt 带旧值，updateById 会原样写回，MySQL 的 ON UPDATE CURRENT_TIMESTAMP
     * 因“显式赋值”而不触发，所以每次更新都覆盖为当前时间。
     */
    @Bean
    public MetaObjectHandler auditFieldHandler() {
        return new MetaObjectHandler() {
            @Override
            public void insertFill(MetaObject mo) {
                if (mo.hasSetter("updatedAt") && getFieldValByName("updatedAt", mo) == null) {
                    setFieldValByName("updatedAt", LocalDateTime.now(), mo);
                }
            }

            @Override
            public void updateFill(MetaObject mo) {
                if (mo.hasSetter("updatedAt")) setFieldValByName("updatedAt", LocalDateTime.now(), mo);
            }
        };
    }
}
