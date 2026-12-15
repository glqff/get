package com.get.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import com.get.common.JsonNodeTypeHandler;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

/** 指标治理：按提问频次自动解析、治理推送、阈值定时任务 */
public final class MetricOpsEntities {
    private MetricOpsEntities() {}

    /** 指标自动解析配置（每个空间一行；没有这一行时按默认值） */
    @Data
    @TableName("metric_auto_config")
    public static class MetricAutoConfig {
        @TableId(type = IdType.INPUT)
        private String spaceId;
        private Boolean enabled;
        /** HH:mm，每天几点解析前一天（T）的问数记录 */
        private String runTime;
        private Integer windowDays;
        private Integer uvGt;
        private Integer countGt;
        private Integer singleGt;
        /** active=直接生效 / draft=先放草稿 */
        private String publishStatus;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private LocalDate lastBizDate;
        private Long updatedBy;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName(value = "metric_parse_run", autoResultMap = true)
    public static class MetricParseRun {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private LocalDate bizDate;
        /** schedule/manual */
        private String triggerType;
        /** running/success/failed */
        private String status;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode stats;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String error;
        private Long inputTokens;
        private Long outputTokens;
        private Long operatorId;
        private LocalDateTime startedAt;
        private LocalDateTime finishedAt;
    }

    @Data
    @TableName(value = "metric_candidate", autoResultMap = true)
    public static class MetricCandidate {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private Long runId;
        private LocalDate bizDate;
        private String fingerprint;
        private String name;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode nameVariants;
        private Integer uv;
        private Integer askCount;
        private Integer maxUserCount;
        private Boolean qualified;
        /** created/same_exists/below/failed */
        private String decision;
        private Long metricId;
        private String domain;
        private String finalName;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode similar;
        private String reason;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode definition;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode samples;
        private LocalDateTime createdAt;
    }

    /** 指标治理推送（kind=governance）与阈值定时任务（kind=alert） */
    @Data
    @TableName(value = "metric_task", autoResultMap = true)
    public static class MetricTask {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private String kind;
        private String name;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String domain;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private Long metricId;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode config;
        /** 5 段 cron：分 时 日 月 周 */
        private String cron;
        private String channelId;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String chatId;
        private Boolean enabled;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private LocalDateTime nextRunAt;
        private LocalDateTime lastRunAt;
        private String lastStatus;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String lastMessage;
        private Long ownerId;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName(value = "metric_task_run", autoResultMap = true)
    public static class MetricTaskRun {
        @TableId(type = IdType.AUTO)
        private Long id;
        private Long taskId;
        private String spaceId;
        /** schedule/manual */
        private String triggerType;
        /** sent/quiet/failed */
        private String status;
        private Boolean triggered;
        private String summary;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode card;
        private String error;
        private Long durationMs;
        private LocalDateTime startedAt;
    }

    /** 指标物化加速设置（每个空间一行；没有这一行时按默认值） */
    @Data
    @TableName("metric_mv_config")
    public static class MetricMvConfig {
        @TableId(type = IdType.INPUT)
        private String spaceId;
        private Boolean autoCreate;
        /** hourly / daily@HH:mm / manual */
        private String refresh;
        private Integer maxDims;
        private Integer ndvLimit;
        private Boolean skipLowGain;
        private Long updatedBy;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    /** 指标物化加速（每个指标一行） */
    @Data
    @TableName(value = "metric_mv", autoResultMap = true)
    public static class MetricMv {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private Long metricId;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private Long pluginId;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String engine;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String mvName;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String mvDatabase;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String baseTable;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String timeColumn;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String timeKind;
        @TableField(typeHandler = JsonNodeTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
        private JsonNode dims;
        @TableField(typeHandler = JsonNodeTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
        private JsonNode customDims;
        @TableField(typeHandler = JsonNodeTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
        private JsonNode plan;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String definition;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String ddl;
        private String refresh;
        /** pending/building/ready/stale/failed/unsupported/skipped/off */
        private String status;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String message;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private Long rowsCount;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private Long baseRows;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private LocalDateTime lastRefreshAt;
        @TableField(typeHandler = JsonNodeTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
        private JsonNode verify;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private LocalDateTime verifiedAt;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String caliberHash;
        private LocalDateTime checkedAt;
        private Long updatedBy;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    /** 低频指标自动清理设置（每个空间一行；没有这一行时按默认值） */
    @Data
    @TableName(value = "metric_cleanup_config", autoResultMap = true)
    public static class MetricCleanupConfig {
        @TableId(type = IdType.INPUT)
        private String spaceId;
        private Boolean enabled;
        /** 连续多少天没人使用算低频 */
        private Integer idleDays;
        /** 标记为待清理后再等多少天才移进回收站 */
        private Integer graceDays;
        /** 回收站保留多少天 */
        private Integer retentionDays;
        /** HH:mm，每天几点检查 */
        private String runTime;
        private LocalDate lastRunDate;
        private LocalDateTime lastRunAt;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode lastStats;
        private Long updatedBy;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    /** 低频清理的按指标域设置：没有这一行的指标域跟空间默认；三个天数为空的项也跟空间默认 */
    @Data
    @TableName(value = "metric_cleanup_domain", autoResultMap = true)
    public static class MetricCleanupDomain {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        /** 指标域；空串 = 未分域的指标 */
        private String domain;
        /** false = 这个域的指标不参与低频清理 */
        private Boolean enabled;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private Integer idleDays;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private Integer graceDays;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private Integer retentionDays;
        private Long updatedBy;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    /** 指标回收站：低频清理移进来的指标，保留期内可以恢复 */
    @Data
    @TableName(value = "metric_recycle", autoResultMap = true)
    public static class MetricRecycle {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private Long metricId;
        private String code;
        private String name;
        private String domain;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode snapshot;
        private String reason;
        private Integer idleDays;
        private LocalDateTime lastActiveAt;
        private Long deletedBy;
        private LocalDateTime deletedAt;
        private LocalDate purgeAt;
    }

    /** 低频清理记录 */
    @Data
    @TableName("metric_cleanup_log")
    public static class MetricCleanupLog {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private Long metricId;
        private String code;
        private String name;
        /** flagged / unflagged / kept / pinned / unpinned / recycled / restored / purged */
        private String action;
        private String detail;
        private Long operatorId;
        private LocalDateTime createdAt;
    }
}
