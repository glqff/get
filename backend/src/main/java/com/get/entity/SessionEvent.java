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

/** 执行步骤（Session 事件流）。type: input/step/model/tool/agent/status/error */
@Data
@TableName("session_event")
public class SessionEvent {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String sessionId;
    private Long turnId;
    private Long runId;
    private Integer seq;
    private String type;
    /** 步骤 key / 工具名 / 模型名 */
    private String name;
    private String content;
    private String result;
    /** ok/error/running */
    private String status;
    private Long durationMs;
    private Integer inputTokens;
    private Integer outputTokens;
    private LocalDateTime startedAt;
    private LocalDateTime createdAt;
}
