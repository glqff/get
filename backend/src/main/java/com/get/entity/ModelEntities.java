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

public final class ModelEntities {
    private ModelEntities() {}

    @Data
    @TableName("model_provider")
    public static class ModelProvider {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private String providerKey;
        private String name;
        private String baseUrl;
        @JsonIgnore
        private String apiKeyEnc;
        /** anthropic/openai-completions/openai-responses */
        private String apiType;
        private String status;
        private Long createdBy;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName(value = "model_def", autoResultMap = true)
    public static class ModelDef {
        @TableId(type = IdType.AUTO)
        private Long id;
        private Long providerId;
        private String modelId;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String displayName;
        /** 推理强度 low/medium/high/xhigh/max */
        private String level;
        private Integer contextWindow;
        private Integer maxTokens;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private BigDecimal inputPrice;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private BigDecimal outputPrice;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private BigDecimal cachePrice;
        private Boolean isDefault;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode extra;
        private LocalDateTime createdAt;
    }
}
