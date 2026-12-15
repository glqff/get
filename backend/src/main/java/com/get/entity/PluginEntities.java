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

import java.math.BigDecimal;
import java.time.LocalDateTime;

public final class PluginEntities {
    private PluginEntities() {}

    @Data
    @TableName(value = "skill", autoResultMap = true)
    public static class Skill {
        @TableId(type = IdType.INPUT)
        private String id;
        private String spaceId;
        private String name;
        private String description;
        private String category;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode tags;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode triggerWords;
        private Long authorId;
        private String currentVersion;
        private Integer callCount;
        private Boolean enabled;
        private Boolean builtin;
        private String status;
        private String indexStatus;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName("skill_version")
    public static class SkillVersion {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String skillId;
        private String version;
        /** SKILL.md 正文 */
        private String content;
        private String dirPath;
        private Integer fileCount;
        private Long totalSize;
        private Long createdBy;
        private LocalDateTime createdAt;
    }

    /** MCP 服务 / 数据源。transport=builtin 表示由执行器以 stdio 拉起内置 SQL MCP Server。 */
    @Data
    @TableName(value = "tool_plugin", autoResultMap = true)
    public static class ToolPlugin {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private String type;
        /** mcpServers 中的键名 */
        private String pluginKey;
        private String name;
        private String description;
        /** doris/starrocks/clickhouse/mysql/hive/jdbc/custom */
        private String dsType;
        /** builtin/stdio/streamable-http/sse */
        private String transport;
        private String endpoint;
        private String authMode;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode headers;
        /** {host,port,user,database,params,command,args,env,toolMap,timeout} */
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode config;
        /** AES 加密的 {password, token, env:{}, headers:{}} */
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

    @Data
    @TableName(value = "tool_item", autoResultMap = true)
    public static class ToolItem {
        @TableId(type = IdType.AUTO)
        private Long id;
        private Long pluginId;
        private String name;
        private String description;
        private String riskLevel;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode inputSchema;
        private Boolean enabled;
        private LocalDateTime createdAt;
    }

    /** 数据表元数据：从 MCP 数据源同步，向量化后用于选表 */
    @Data
    @TableName(value = "table_meta", autoResultMap = true)
    public static class TableMeta {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private Long pluginId;
        private String dbName;
        private String tableName;
        private String tableComment;
        /** [{name,type,comment,key}] */
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode columnsJson;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String timeColumn;
        private Long rowCount;
        private Boolean enabled;
        private String indexStatus;
        private LocalDateTime syncedAt;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    /** 平台管理员上传的 JDBC 驱动 jar（全平台共用） */
    @Data
    @TableName("jdbc_driver")
    public static class JdbcDriver {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String name;
        private String fileName;
        private String sha256;
        private Long size;
        private String driverClasses;
        private String version;
        private Long createdBy;
        private LocalDateTime createdAt;
    }
}
