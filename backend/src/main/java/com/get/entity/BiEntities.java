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

public final class BiEntities {
    private BiEntities() {}

    /** 指标元数据（可编辑；支持 AI 读取 SQL 自动登记；问数时缺失则由 AI 自动生成 source=ai_generated） */
    @Data
    @TableName(value = "metric_def", autoResultMap = true)
    public static class MetricDef {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private String code;
        private String name;
        /** atomic=原子 / derived=派生 / composite=复合 */
        private String metricType;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String unit;
        /** day/week/month/quarter/year/realtime */
        private String period;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String domain;
        /** L1 公开 / L2 内部 / L3 敏感 / L4 机密 */
        private String securityLevel;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode dimensions;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode sourceTables;
        /** 依赖的指标 id（血缘）：派生指标→所基于的原子指标（0~1 个）；复合指标→参与计算的派生指标（至少 1 个）；原子指标为空 */
        @TableField(typeHandler = JsonNodeTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
        private JsonNode dependsOn;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String caliber;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String caliberSql;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private Long pluginId;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String timeColumn;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode synonyms;
        /** active/draft/disabled */
        private String status;
        /** manual/ai_generated/sql_import */
        private String source;
        private String indexStatus;
        private Integer useCount;
        /** 最近一次被使用：真人问数命中（不含评测 / RSI）、试跑口径、定时任务取数 */
        private LocalDateTime lastUsedAt;
        /** 最近一次有人维护：修改指标，或在低频清理里点「还要用」 */
        private LocalDateTime lastMaintainedAt;
        /** 在指标白名单里（原「长期保留」）：不参与低频清理，也不进治理日报的待治理、自动解析不改它 */
        private Boolean keepForever;
        /** 加入白名单的原因 / 谁加的 / 什么时候加的（移出白名单时清空） */
        private String whitelistReason;
        private Long whitelistedBy;
        private LocalDateTime whitelistedAt;
        /** 低频清理：被标记为待清理后，到这一天移进回收站（置空走 LambdaUpdateWrapper） */
        private java.time.LocalDate cleanupAt;
        private Long createdBy;
        private Long updatedBy;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    /** 数据过滤 Harness 规则 */
    @Data
    @TableName(value = "harness_rule", autoResultMap = true)
    public static class HarnessRule {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private String name;
        private String description;
        /** row_filter/time_filter/column_mask/column_deny/row_limit/join_policy/memory_filter */
        private String ruleType;
        /** space/role/user */
        private String scopeType;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String scopeRef;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String tablePattern;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode config;
        private Integer priority;
        private Boolean enabled;
        private Boolean isSystem;
        private Long createdBy;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName(value = "favorite", autoResultMap = true)
    public static class Favorite {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private Long userId;
        private String title;
        /** chart/table/sql/insight/summary */
        private String itemType;
        @TableField(updateStrategy = FieldStrategy.ALWAYS)
        private String folder;
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode tags;
        private String sessionId;
        private Long turnId;
        /** 快照：图表数据/表格/SQL/文本 + 重新取数所需信息 */
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode payload;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    @Data
    @TableName(value = "report", autoResultMap = true)
    public static class Report {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private Long ownerId;
        private String title;
        private String description;
        /** [{id, type: favorite|text|kpi|section, favoriteId?, tab?, span(1-12), height, title, desc, chartType, hideHeader, options}] */
        @TableField(typeHandler = JsonNodeTypeHandler.class)
        private JsonNode layout;
        private String summary;
        private String status;
        /** 报表样式（一键美化）：{preset, at, before: {layout, style}}；null = 默认样式 */
        @TableField(typeHandler = JsonNodeTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
        private JsonNode style;
        /** 所在文件夹（报表广场）；null = 不在文件夹里。只通过「移动到文件夹」改（整行保存报表时不写这一列，免得把别人刚做的移动盖掉） */
        @TableField(updateStrategy = FieldStrategy.NEVER)
        private Long folderId;
        /** 报表设置：{tabs: [{id, title, filters}], tabStyle: underline|divider|block|capsule, toc: {show}}；null = 默认（不分 Tab） */
        @TableField(typeHandler = JsonNodeTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
        private JsonNode config;
        /** 最近一次被打开（看报表页、对外 AI 读取、推送）；只由 ReportMapper.touchView 写，整行保存时不写 */
        @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
        private LocalDateTime lastViewedAt;
        @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
        private Long lastViewedBy;
        /** 累计打开次数（同一个人 30 分钟内重复打开只算一次；从上线这个功能那天开始统计） */
        @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
        private Integer viewCount;
        private LocalDateTime createdAt;
        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;
    }

    /** 报表广场的文件夹：空间内共享，只有一层 */
    @Data
    @TableName("report_folder")
    public static class ReportFolder {
        @TableId(type = IdType.AUTO)
        private Long id;
        private String spaceId;
        private String name;
        private Long createdBy;
        private LocalDateTime createdAt;
        private LocalDateTime updatedAt;
    }
}
