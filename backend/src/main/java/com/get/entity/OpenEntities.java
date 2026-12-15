package com.get.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import com.get.common.JsonNodeTypeHandler;
import lombok.Data;

import java.time.LocalDateTime;

/** 对外开放相关的表：访问令牌（GET 的 MCP 服务用）、CLI 工具 */
public final class OpenEntities {
    private OpenEntities() {}

    /** 访问令牌：外部 AI 通过 GET 的 MCP 服务调用平台时使用。只存哈希，明文只在创建时返回一次 */
    @Data
    @TableName("api_token")
    public static class ApiToken {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private Long userId;
        private String name;
        /** 令牌开头几位，仅用于在界面上辨认 */
        private String prefix;
        @JsonIgnore
        private String tokenHash;
        private String scope;
        private LocalDateTime expiresAt;
        private LocalDateTime lastUsedAt;
        private Boolean revoked;
        private LocalDateTime createdAt;
    }

    /** CLI 工具：登记在空间里、可供 AI 调用的命令行程序。执行策略见执行器 app/cli_tools.py */
    @Data
    @TableName(value = "cli_tool", autoResultMap = true)
    public static class CliTool {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        /** 工具键名：AI 调用时用它指代这个 CLI */
        private String toolKey;
        private String name;
        private String description;
        /** lark=飞书 CLI / custom=自定义 */
        private String preset;
        /** 可执行文件名（必须在执行器容器里，且被放行） */
        private String command;
        /** 允许执行到哪一级：read / write / high-risk-write */
        private String maxRisk;
        /** {appId, brand, channelId, baseArgs, env, rules:[{prefix,risk,note}], timeout} */
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode config;
        /** AES 加密的 {appSecret, env:{}} */
        @JsonIgnore
        private String secretEnc;
        private Boolean enabled;
        /** unknown/ok/error */
        private String status;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String statusMessage;
        private LocalDateTime lastCheckedAt;
        private Long createdBy;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }
}
