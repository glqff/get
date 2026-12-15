package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.config.AppProperties;
import com.get.entity.ChatTurn;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.ToolPluginMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 问数结果的二次编辑：在 AI 给出的图表 / 表格上改分组、计算、过滤、计算字段筛选、排序、TopN、时间范围，然后重新查询。
 * 不经过大模型，生成的 SQL 同样过数据过滤 Harness。
 * <ul>
 *   <li>拆解和执行都在执行器（/query/edit/*）；源头 SQL 每次都用这一步 AI 原始的 SQL，不接受前端传来的 SQL；</li>
 *   <li>确定后把这一步的 SQL、图表 / 表格改成编辑后的结果写回回合，收藏、推送、报表用的都是编辑后的版本；</li>
 *   <li>第一次编辑时把 AI 原来的那一步、图表、表格存进 result.edits[步骤 id].original，可以一键恢复。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class TurnEditService {
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ChatTurnMapper turnMapper;
    private final ToolPluginMapper pluginMapper;
    private final McpService mcpService;
    private final HarnessService harnessService;
    private final SpaceService spaceService;
    private final ExecutorClient executor;
    private final SessionHub hub;
    private final AppProperties props;

    /** 一步查询的上下文：当前的步骤、AI 原始的步骤、数据源 */
    private record Ctx(ObjectNode step, JsonNode original, ToolPlugin plugin, boolean tableSource) {}

    // ================================================================== 对外

    /** 拆解：字段、能改到什么程度、当前的查询条件（编辑过的返回编辑后的条件） */
    public ObjectNode spec(ChatTurn t, String stepId) {
        ObjectNode r = result(t);
        Ctx c = ctx(t, r, stepId);
        ObjectNode req = base(t, c, r);
        JsonNode resp = executor.post("/query/edit/parse", req, 120);
        ObjectNode out = resp.isObject() ? ((ObjectNode) resp).deepCopy() : Json.obj();
        JsonNode e = r.path("edits").path(stepId);
        if (e.has("spec") && out.path("editable").asBoolean(false)) {
            out.set("spec", e.get("spec"));
            out.put("edited", true);
            out.put("editedAt", e.path("edited_at").asText(""));
        }
        out.put("stepId", stepId);
        out.put("tableSource", c.tableSource());
        return out;
    }

    /** 按改过的条件重新查询，写回回合；返回更新后的回合 */
    public ChatTurn run(ChatTurn t, String stepId, String chartId, JsonNode spec, Long userId) {
        requireOwner(t);
        BizException.check(spec != null && spec.isObject(), "查询条件不能为空");
        ObjectNode r = result(t).deepCopy();
        Ctx c = ctx(t, r, stepId);
        ObjectNode chart = findChart(r, stepId, chartId);
        ObjectNode req = base(t, c, r);
        req.set("spec", spec);
        if (chart != null) req.set("chart", chart);
        if (c.tableSource() && r.path("table").isObject()) req.set("table", r.get("table"));
        req.put("today", LocalDate.now(ZoneId.of(props.getTimezone())).toString());
        JsonNode resp = executor.post("/query/edit/run", req, 300);
        if (!resp.path("ok").asBoolean(false)) {
            String err = resp.path("error").asText("");
            throw new BizException("重新查询失败：" + (err.isBlank() ? "未知错误" : err));
        }

        // 第一次编辑：存下 AI 原来的版本
        ObjectNode edits = r.has("edits") && r.get("edits").isObject() ? (ObjectNode) r.get("edits") : r.putObject("edits");
        ObjectNode e = edits.has(stepId) && edits.get(stepId).isObject() ? (ObjectNode) edits.get(stepId) : edits.putObject(stepId);
        if (!e.has("original")) {
            ObjectNode o = e.putObject("original");
            o.set("step", c.step().deepCopy());
            ArrayNode cs = o.putArray("charts");
            for (JsonNode ch : r.path("charts")) if (stepId.equals(ch.path("source_step").asText())) cs.add(ch.deepCopy());
            if (c.tableSource() && r.path("table").isObject()) o.set("table", r.get("table").deepCopy());
        }
        e.set("spec", resp.path("spec"));
        e.put("edited_at", LocalDateTime.now().format(TS));
        if (userId != null) e.put("edited_by", userId);
        e.put("count", e.path("count").asInt(0) + 1);
        e.set("notes", resp.path("notes").isArray() ? resp.get("notes") : Json.arr());

        // 这一步：SQL、行数、规划时给图表定的类目和系列都换成编辑后的
        JsonNode patch = resp.path("step_patch");
        if (patch.isObject()) {
            patch.fields().forEachRemaining(f -> {
                if (f.getValue() == null || f.getValue().isNull()) c.step().remove(f.getKey());
                else c.step().set(f.getKey(), f.getValue());
            });
        }
        c.step().remove("template");
        // 图表 / 表格
        if (chart != null && resp.path("chart").isObject()) {
            ObjectNode nc = ((ObjectNode) resp.get("chart")).deepCopy();
            nc.put("id", chart.path("id").asText("c1"));
            nc.put("source_step", stepId);
            ArrayNode charts = (ArrayNode) r.get("charts");
            for (int i = 0; i < charts.size(); i++) {
                if (chart.path("id").asText().equals(charts.get(i).path("id").asText())) charts.set(i, nc);
            }
        }
        if (c.tableSource() && resp.path("table").isObject()) r.set("table", resp.get("table"));
        save(t, r);
        return t;
    }

    /** 恢复 AI 原来的结果 */
    public ChatTurn reset(ChatTurn t, String stepId) {
        requireOwner(t);
        ObjectNode r = result(t).deepCopy();
        JsonNode o = r.path("edits").path(stepId).path("original");
        BizException.check(o.isObject(), "这一步没有编辑过");
        ArrayNode steps = (ArrayNode) r.get("sql_steps");
        for (int i = 0; i < steps.size(); i++) {
            if (stepId.equals(steps.get(i).path("id").asText()) && o.path("step").isObject()) steps.set(i, o.get("step").deepCopy());
        }
        if (r.path("charts").isArray()) {
            ArrayNode charts = (ArrayNode) r.get("charts");
            for (JsonNode oc : o.path("charts")) {
                for (int i = 0; i < charts.size(); i++) {
                    if (oc.path("id").asText().equals(charts.get(i).path("id").asText())) charts.set(i, oc.deepCopy());
                }
            }
        }
        if (o.path("table").isObject()) r.set("table", o.get("table").deepCopy());
        ((ObjectNode) r.get("edits")).remove(stepId);
        if (r.get("edits").isEmpty()) r.remove("edits");
        save(t, r);
        return t;
    }

    /** 过滤条件取值的候选 */
    public JsonNode values(ChatTurn t, String stepId, String field, String keyword) {
        ObjectNode r = result(t);
        Ctx c = ctx(t, r, stepId);
        ObjectNode req = base(t, c, r);
        req.put("field", field == null ? "" : field);
        req.put("keyword", keyword == null ? "" : keyword.trim());
        req.put("today", LocalDate.now(ZoneId.of(props.getTimezone())).toString());
        return executor.post("/query/edit/values", req, 60);
    }

    // ================================================================== 工具

    private static ObjectNode result(ChatTurn t) {
        BizException.check("success".equals(t.getStatus()), "只有执行成功的回合可以编辑");
        BizException.check(t.getResult() != null && t.getResult().isObject() && t.getResult().path("sql_steps").isArray(), "这个回合没有查询结果");
        return (ObjectNode) t.getResult();
    }

    private void requireOwner(ChatTurn t) {
        BizException.check(t.getUserId() == null || t.getUserId().equals(UserContext.userId()), "只能编辑自己的问数结果");
    }

    private Ctx ctx(ChatTurn t, ObjectNode r, String stepId) {
        BizException.check(stepId != null && !stepId.isBlank(), "缺少要编辑的查询步骤");
        ObjectNode step = null;
        for (JsonNode s : r.path("sql_steps")) {
            if (stepId.equals(s.path("id").asText()) && s.isObject()) step = (ObjectNode) s;
        }
        BizException.check(step != null, "找不到这一步查询");
        JsonNode original = r.path("edits").path(stepId).path("original").path("step");
        if (!original.isObject()) original = step;
        ToolPlugin p = resolveServer(t.getSpaceId(), original.path("server").asText(""));
        BizException.check(p != null, "没有可用的数据源，无法重新查询");
        // 明细表来自哪一步：意图是明细、且这一步是明细步骤（或者只有这一步）
        boolean tableSource = r.path("table").isObject() && !r.path("combine").isObject()
                && ("detail".equals(original.path("purpose").asText()) || r.path("sql_steps").size() == 1);
        return new Ctx(step, original, p, tableSource);
    }

    private ObjectNode base(ChatTurn t, Ctx c, ObjectNode r) {
        ObjectNode req = Json.obj();
        req.set("server", mcpService.executorSpec(c.plugin()));
        req.put("sql", c.original().path("sql").asText(""));
        req.set("step", c.original());
        if (c.tableSource() && r.path("table").path("columns").isArray()) {
            // 明细表的列类型和中文表头：结果模式下拆不出字段注释时用
            JsonNode orig = r.path("edits").path(c.step().path("id").asText()).path("original").path("table").path("columns");
            req.set("columns", orig.isArray() ? orig : r.path("table").path("columns"));
        }
        // AI 原来那张图：早期的回合没保存类目 / 系列名称，拆解时用图上的名称
        String sid = c.step().path("id").asText();
        JsonNode oc = r.path("edits").path(sid).path("original").path("charts").path(0);
        if (oc.isObject()) req.set("label_chart", oc);
        else {
            ObjectNode cur = findChart(r, sid, null);
            if (cur != null) req.set("label_chart", cur);
        }
        req.set("harness", harnessService.payload(t.getSpaceId(), UserContext.userId(), UserContext.roleCode(), UserContext.perms()));
        req.set("user", userNode(t.getSpaceId()));
        return req;
    }

    private static ObjectNode findChart(ObjectNode r, String stepId, String chartId) {
        JsonNode charts = r.path("charts");
        if (!charts.isArray()) return null;
        for (JsonNode c : charts) {
            if (chartId != null && !chartId.isBlank() && chartId.equals(c.path("id").asText()) && stepId.equals(c.path("source_step").asText())) return (ObjectNode) c;
        }
        for (JsonNode c : charts) if (stepId.equals(c.path("source_step").asText())) return (ObjectNode) c;
        return null;
    }

    private void save(ChatTurn t, ObjectNode r) {
        BizException.check(Json.write(r).length() <= 6_000_000, "编辑后的结果过大");
        ChatTurn u = new ChatTurn();
        u.setId(t.getId());
        u.setResult(r);
        turnMapper.updateById(u);
        t.setResult(r);
        hub.publish(t.getSessionId(), "turn", t);
    }

    private ToolPlugin resolveServer(String spaceId, String key) {
        ToolPlugin p = null;
        if (key != null && !key.isBlank()) {
            p = pluginMapper.selectOne(new LambdaQueryWrapper<ToolPlugin>()
                    .eq(ToolPlugin::getSpaceId, spaceId).eq(ToolPlugin::getPluginKey, key).last("limit 1"));
        }
        if (p == null || !Boolean.TRUE.equals(p.getEnabled())) p = mcpService.defaultServer(spaceId);
        return p;
    }

    /** 执行器做行级过滤模板替换时用到的当前用户信息 */
    private ObjectNode userNode(String spaceId) {
        ObjectNode u = Json.obj();
        u.put("id", UserContext.userId());
        u.put("username", UserContext.username());
        UserContext.Ctx c = UserContext.get();
        u.put("display_name", c == null ? "" : c.getDisplayName());
        u.put("role", UserContext.roleCode());
        u.set("attrs", spaceService.memberAttrs(spaceId, UserContext.userId()));
        return u;
    }
}
