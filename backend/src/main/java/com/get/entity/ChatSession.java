package com.get.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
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

@Data
@TableName("chat_session")
public class ChatSession {
    @TableId(type = IdType.INPUT)
    private String id;
    private String spaceId;
    private String agentId;
    private String title;
    /** web/feishu/wecom/dingtalk/webhook/eval/rsi */
    private String source;
    private String sourceRef;
    /** idle/running/completed/failed/stopped */
    private String status;
    private String modelRef;
    private Long creatorId;
    private Integer turnCount;
    private Long inputTokens;
    private Long outputTokens;
    private Long cacheRead;
    private Long cacheWrite;
    /** 最近一次上下文总结 */
    private String summary;
    private LocalDateTime lastEventAt;
    private LocalDateTime createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
