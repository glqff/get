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

public final class OpsEntities {
    private OpsEntities() {}

    @Data
    @TableName(value = "message_channel", autoResultMap = true)
    public static class MessageChannel {
        @TableId(type = IdType.INPUT)
        private String id;
        private String spaceId;
        /** feishu/wecom/dingtalk/webhook */
        private String type;
        private String name;
        private String appId;
        @JsonIgnore
        private String appSecretEnc;
        private String botName;
        private String agentId;
        /** {defaultChatId, webhookUrl, signSecretEnc, inbound, requireMention, replyInThread ...} */
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode settings;
        private String webhookToken;
        private Boolean isDefault;
        /** active/disabled/error */
        private String status;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String statusMessage;
        private Long createdBy;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName(value = "file_info", autoResultMap = true)
    public static class FileInfo {
        @TableId(type = IdType.INPUT)
        private String id;
        private String spaceId;
        private String name;
        private String fileName;
        /** upload=上传文件 / artifact=问数产物 */
        private String category;
        /** manual/chat/agent */
        private String source;
        private Long size;
        private String mimeType;
        private String dirPath;
        private String storagePath;
        private String sessionId;
        private Long turnId;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode metadata;
        private Long uploaderId;
        private LocalDateTime createdAt;
    }

    /** 记忆库：kind=user 用户记忆库（人工维护）；kind=llm 大模型记忆库（记忆 Agent 维护） */
    @Data
    @TableName("memory_store")
    public static class MemoryStore {
        @TableId(type = IdType.INPUT)
        private String id;
        private String spaceId;
        private String name;
        private String description;
        private String kind;
        private Boolean isDefault;
        private String status;
        private Long createdBy;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName(value = "memory_doc", autoResultMap = true)
    public static class MemoryDoc {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String storeId;
        private String spaceId;
        private String path;
        /** 所在文件夹；0 = 库的根目录 */
        private Long folderId;
        private String title;
        private String content;
        /** term/caliber/sql_pattern/filter_rule/preference/correction/schema_note/note */
        private String category;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode tags;
        /** manual/upload/annotation/copied/agent/rsi */
        private String source;
        private Long originDocId;
        private Integer originVersion;
        private Long scopeUserId;
        private BigDecimal confidence;
        private Integer version;
        /** active/candidate/rejected/archived */
        private String status;
        private Long size;
        private String indexStatus;
        private Integer chunkCount;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String indexError;
        private Integer hitCount;
        private LocalDateTime lastHitAt;
        private String updatedBy;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName("memory_folder")
    public static class MemoryFolder {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String storeId;
        private String spaceId;
        /** 上级文件夹；0 = 库的根目录 */
        private Long parentId;
        private String name;
        private Long createdBy;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName("memory_revision")
    public static class MemoryRevision {
        @TableId(type = IdType.AUTO)
        private Long id;
        private Long docId;
        private String storeId;
        private Integer version;
        private String title;
        private String content;
        /** create/update/merge/copy/rollback/accept/reject/delete */
        private String changeType;
        private String reason;
        private String sourceRef;
        private String operator;
        private LocalDateTime createdAt;
    }
}
