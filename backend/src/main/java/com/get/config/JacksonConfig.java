package com.get.config;

import com.fasterxml.jackson.datatype.jsr310.deser.LocalDateTimeDeserializer;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateTimeSerializer;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 接口里的 LocalDateTime 统一输出 / 接收 "yyyy-MM-dd HH:mm:ss"。
 * spring.jackson.date-format 只对 java.util.Date 生效，不加这个配置实体里的时间会是带 T 的 ISO 格式，
 * 与 Json.M（SSE 推送、手工拼装的响应）不一致。
 */
@Configuration
public class JacksonConfig {
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer localDateTimeFormat() {
        return b -> b.serializerByType(LocalDateTime.class, new LocalDateTimeSerializer(FMT))
                .deserializerByType(LocalDateTime.class, new LocalDateTimeDeserializer(FMT));
    }
}
