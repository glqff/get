package com.get.entity;

/**
 * 实体总览（均为 MyBatis-Plus 实体，JSON 列用 JsonNode + JsonNodeTypeHandler）：
 * <ul>
 *   <li>顶层类：{@link User} {@link Space} {@link SpaceRole} {@link SpaceMember} {@link Agent}
 *       {@link ChatSession} {@link ChatTurn} {@link SessionEvent} {@link AgentRun}</li>
 *   <li>{@link ModelEntities}：ModelProvider / ModelDef</li>
 *   <li>{@link PluginEntities}：Skill / SkillVersion / ToolPlugin(MCP 数据源) / ToolItem / TableMeta</li>
 *   <li>{@link BiEntities}：MetricDef / HarnessRule / Favorite / Report</li>
 *   <li>{@link OpsEntities}：MessageChannel / FileInfo / MemoryStore / MemoryDoc / MemoryRevision</li>
 *   <li>{@link EvalEntities}：EvalCase / EvalTask / EvalRun / EvalResult / EvalAnnotation / RsiRun / RsiIteration</li>
 * </ul>
 */
public final class CoreEntities {
    private CoreEntities() {}
}
