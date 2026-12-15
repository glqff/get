package com.get.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;

@Data
@ConfigurationProperties(prefix = "get")
public class AppProperties {
    private String dataDir = "../data";
    private String executorUrl = "http://127.0.0.1:8690";
    private String backendUrl = "http://127.0.0.1:8680";
    private String publicUrl = "http://localhost:5673";
    private String secret;
    private String internalToken;
    private String timezone = "Asia/Shanghai";
    private Seed seed = new Seed();

    public Path dataRoot() {
        return Path.of(dataDir).toAbsolutePath().normalize();
    }

    /** 首个空间创建时写入的默认配置（模型网关、飞书通道、数据源），之后都在界面维护 */
    @Data
    public static class Seed {
        private String llmBaseUrl;
        private String llmApiKey;
        private String llmModel = "claude-opus-5-5";
        private String llmApiType = "anthropic";
        private String feishuAppId;
        private String feishuAppSecret;
        private String feishuChatId;
        private String dsType = "doris";
        private String dsName;
        private String dsHost;
        private Integer dsPort = 9030;
        private String dsUser = "root";
        private String dsPassword;
        private String dsDatabase;
        /** 初始管理员（可选，库里没有任何用户时才创建） */
        private String adminUsername;
        private String adminPassword;
        private String adminEmail;
        private String adminName;
    }
}
