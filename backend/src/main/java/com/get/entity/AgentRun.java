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

/** Agent 执行数据（用量统计来源）。主 Agent 与记忆 Agent 的执行分别记录，trigger_type 区分触发来源。 */
@Data
@TableName(value = "agent_run", autoResultMap = true)
public class AgentRun {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String spaceId;
    private String agentId;
    private String sessionId;
    private Long turnId;
    private Long userId;
    /** web/feishu/wecom/dingtalk/webhook/eval/rsi/memory/api */
    private String triggerType;
    /** chat/summary/reflect/sync/propose/judge/metric_register ... */
    private String purpose;
    private String modelRef;
    /** running/success/failed/stopped */
    private String status;
    private Long inputTokens;
    private Long outputTokens;
    private Long cacheRead;
    private Long cacheWrite;
    private BigDecimal cost;
    private Integer turns;
    private Integer toolCalls;
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode skillsUsed;
    private String intent;
    private Long durationMs;
    private String error;
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode detail;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
}
