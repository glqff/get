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

/** 问数回合：一次提问 + 一份结构化结果（四象限区块、图表数据、明细前 200 行、CSV 文件等） */
@Data
@TableName(value = "chat_turn", autoResultMap = true)
public class ChatTurn {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String sessionId;
    private String spaceId;
    private Long runId;
    private Long userId;
    /** 提问人：u:用户 id；通道里提问为「通道类型:发送人」。统计一个指标被多少人问到时用 */
    private String asker;
    private Integer seq;
    private String question;
    private String rewritten;
    /** metric/detail/analysis/chat/summary */
    private String intent;
    /** running/success/failed/stopped */
    private String status;
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode metricCodes;
    private String sqlText;
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode result;
    private String answer;
    private String error;
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode overrides;
    /** 1 赞 / -1 踩 */
    private Integer rating;
    private String feedback;
    /** 记忆 Agent 处理状态 pending/done/skipped/failed */
    private String memoryStatus;
    private Long durationMs;
    private LocalDateTime createdAt;
    private LocalDateTime finishedAt;
}
