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

public final class EvalEntities {
    private EvalEntities() {}

    @Data
    @TableName(value = "eval_case", autoResultMap = true)
    public static class EvalCase {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private String question;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String expectedIntent;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String expectedSql;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String expectedNotes;
        private Long pluginId;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode tags;
        private String source;
        private String sourceRef;
        private Boolean enabled;
        private Long createdBy;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName(value = "eval_task", autoResultMap = true)
    public static class EvalTask {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private String name;
        private String description;
        /** session=评测已有问数回合 / benchmark=用评测集重放后评测 */
        private String mode;
        private String judgeModelRef;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode filters;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String criteria;
        private Integer passScore;
        private Boolean skipEvaluated;
        /** manual/schedule */
        private String triggerMode;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String cron;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private LocalDateTime nextFireAt;
        private Boolean enabled;
        private String lastStatus;
        private LocalDateTime lastRunAt;
        private Long creatorId;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName("eval_run")
    public static class EvalRun {
        @TableId(type = IdType.AUTO)
        private Long id;
        private Long taskId;
        private String spaceId;
        /** manual/schedule/rsi */
        private String triggerType;
        /** running/success/partial/failed/stopped */
        private String status;
        private Integer total;
        private Integer done;
        private Integer failed;
        private BigDecimal avgScore;
        private Integer passCount;
        private String error;
        private Long creatorId;
        private LocalDateTime startedAt;
        private LocalDateTime finishedAt;
    }

    @Data
    @TableName(value = "eval_result", autoResultMap = true)
    public static class EvalResult {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private Long taskId;
        private Long runId;
        private Long turnId;
        private Long caseId;
        private String sessionId;
        private String question;
        private String intent;
        private String judgeModelRef;
        /** pending/running/success/failed */
        private String status;
        private BigDecimal score;
        private Boolean passed;
        /** match/mismatch/unknown */
        private String resultMatch;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode dimensions;
        private String summary;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode issues;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode suggestions;
        private String improvedReply;
        private Integer judgeInputTokens;
        private Integer judgeOutputTokens;
        private Long durationMs;
        private String error;
        private LocalDateTime createdAt;
        private LocalDateTime finishedAt;
    }

    @Data
    @TableName(value = "eval_annotation", autoResultMap = true)
    public static class EvalAnnotation {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        /** eval=基于模型评测结果打标 / turn=直接基于问数回合打标 */
        private String mode;
        private Long evalResultId;
        private Long turnId;
        private String sessionId;
        private Integer score;
        /** good/acceptable/bad */
        private String label;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode tags;
        private Boolean agreeWithModel;
        private String comment;
        private String correctedReply;
        private String correctedSql;
        /** 回复内容上的片段标注 [{id, target(answer/insight), kind, quote, prefix, suffix, start, end, comment?, correction?, at}] */
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode marks;
        private Long memoryDocId;
        private Long annotatorId;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    /** 人工打标的抽样批次：按比例随机抽某个 Agent 参与过的记录，交给人工筛查 */
    @Data
    @TableName(value = "annotation_sample", autoResultMap = true)
    public static class AnnotationSample {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private String name;
        /** turn=问数回合 / eval=模型评测结果 */
        private String source;
        /** 抽哪个 Agent 参与过的记录；null = 不限 Agent */
        private String agentId;
        private String agentName;
        /** 最近几天的记录；0 = 不限 */
        private Integer days;
        private BigDecimal percent;
        /** 抽样时符合条件、还没有标注的记录数 */
        private Integer poolSize;
        /** 抽中的回合 id（source=turn）或评测结果 id（source=eval） */
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode itemIds;
        private Long createdBy;
        private LocalDateTime createdAt;
    }

    /** RSI：以评测得分为目标的大模型记忆库自迭代 */
    @Data
    @TableName("rsi_run")
    public static class RsiRun {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private String name;
        /** manual 手动 / schedule 每日定时 */
        private String triggerType;
        private Long evalTaskId;
        private String storeId;
        /** running/success/failed/stopped */
        private String status;
        private Integer maxRounds;
        private BigDecimal targetScore;
        private BigDecimal baselineScore;
        private BigDecimal bestScore;
        private Integer roundsDone;
        private Integer acceptedCount;
        private String summary;
        private String error;
        private Long creatorId;
        private LocalDateTime startedAt;
        private LocalDateTime finishedAt;
    }

    /** RSI 每日定时（每个空间一行；没有这一行时视为未开启） */
    @Data
    @TableName("rsi_schedule")
    public static class RsiSchedule {
        @TableId(type = IdType.INPUT)
        private String spaceId;
        private Boolean enabled;
        /** HH:mm，每天几点跑 */
        private String runTime;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private Long evalTaskId;
        private Integer maxRounds;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private BigDecimal targetScore;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private LocalDateTime nextRunAt;
        private LocalDateTime lastRunAt;
        private Long lastRunId;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String lastMessage;
        private Long updatedBy;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName(value = "rsi_iteration", autoResultMap = true)
    public static class RsiIteration {
        @TableId(type = IdType.AUTO)
        private Long id;
        private Long rsiRunId;
        private Integer roundNo;
        private Long evalRunId;
        private BigDecimal scoreBefore;
        private BigDecimal scoreAfter;
        private Boolean accepted;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode proposals;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode failures;
        private String note;
        private Long inputTokens;
        private Long outputTokens;
        private Long durationMs;
        private LocalDateTime createdAt;
    }
}
