package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.config.AppProperties;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.PluginEntities.TableMeta;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.MetricDefMapper;
import com.get.mapper.Mappers.TableMetaMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 报表里的指标图表：用户把「指标管理」里的指标拖进组件，再放维度，做柱状图 / 折线图 / 饼图、明细表、交叉表。
 * 规范（这里强制，前端拖拽时同样校验）：
 * <ol>
 *   <li>只能用派生指标和复合指标（原子指标不能直接放进报表）；指标要已生效，有带 {time_filter} 的口径 SQL、时间字段和来源表；</li>
 *   <li>同一个组件里的指标必须是同一份数据：同一个数据源、同一组来源表；</li>
 *   <li>放进来的维度必须是这些指标都有的维度（「日期」按各指标的时间字段，所有指标都能用）。</li>
 * </ol>
 * 取数以当前看报表的人的身份经过数据过滤 Harness（和问数一样的行权限、脱敏）；每次打开报表都查最新数据，不存快照。
 */
@Service
@RequiredArgsConstructor
public class ReportMetricService {
    public static final String DATE_DIM = "__date";
    public static final Set<String> CHART_TYPES = Set.of("bar", "line", "pie", "detail", "pivot");
    public static final int MAX_METRICS = 6;
    public static final int MAX_DIMS = 3;
    private static final Set<String> USABLE_TYPES = Set.of("derived", "composite");
    private static final Set<String> FILTER_OPS = Set.of("in", "notin", "=", "!=", "contains", "notcontains", "null", "notnull", ">", ">=", "<", "<=");
    private static final Pattern IDENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,127}$");
    private static final Pattern DAY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Map<String, String> TYPE_NAME = Map.of("atomic", "原子指标", "derived", "派生指标", "composite", "复合指标");

    private final MetricDefMapper metricMapper;
    private final TableMetaMapper tableMetaMapper;
    private final MetricService metricService;
    private final McpService mcpService;
    private final HarnessService harnessService;
    private final SpaceService spaceService;
    private final ExecutorClient executor;
    private final AppProperties props;

    /** 一个指标的「数据」：数据源 + 来源表（小写、去重、排序）；key 相同才能放进同一个组件 */
    private record DataScope(String key, ToolPlugin plugin, List<String> tables) {}

    // ================================================================== 指标库

    /**
     * 拖拽用的指标库：空间里没停用的指标，每个带上能不能放进报表（usable / reason）、数据（data / dataLabel）、
     * 维度（字段名 + 字段注释做的短名称）。返回 {metrics:[...], dateDim:{field, label}}
     */
    public ObjectNode fields(String spaceId) {
        List<MetricDef> list = metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId)
                .ne(MetricDef::getStatus, "disabled").orderByAsc(MetricDef::getDomain).orderByAsc(MetricDef::getName).last("limit 3000"));
        Ctx ctx = ctx(spaceId, list);
        ArrayNode arr = Json.arr();
        for (MetricDef m : list) {
            DataScope s = ctx.scope(m);
            ObjectNode o = Json.obj();
            o.put("id", m.getId());
            o.put("code", m.getCode());
            o.put("name", m.getName());
            o.put("type", m.getMetricType());
            o.put("unit", m.getUnit());
            o.put("domain", m.getDomain());
            o.put("status", m.getStatus());
            o.put("caliber", cut(m.getCaliber(), 200));
            o.put("data", s.key());
            o.put("dataLabel", ctx.dataLabel(s));
            ArrayNode dims = Json.arr();
            for (String f : dimFields(m)) dims.add(Json.obj().put("field", f).put("label", ctx.label(s, f)));
            o.set("dims", dims);
            String reason = unusable(m, s);
            o.put("usable", reason == null);
            if (reason != null) o.put("reason", reason);
            arr.add(o);
        }
        ObjectNode out = Json.obj();
        out.set("metrics", arr);
        out.set("dateDim", Json.obj().put("field", DATE_DIM).put("label", "日期"));
        return out;
    }

    /** 不能放进报表的原因；能放时返回 null */
    private static String unusable(MetricDef m, DataScope s) {
        String type = m.getMetricType() == null ? "" : m.getMetricType();
        if (!USABLE_TYPES.contains(type)) {
            return "atomic".equals(type) ? "是原子指标，报表里只能用派生指标和复合指标（可以先在指标管理里基于它建派生指标）"
                    : "类型不明，报表里只能用派生指标和复合指标";
        }
        if (!"active".equals(m.getStatus())) return "还是草稿，确认口径、改为生效后才能放进报表";
        if (blank(m.getCaliberSql())) return "还没有口径 SQL";
        if (!m.getCaliberSql().contains("{time_filter}")) return "的口径 SQL 里没有 {time_filter} 占位符，没法按时间范围取数";
        if (blank(m.getTimeColumn())) return "没有时间字段，没法按时间范围取数";
        if (s.tables().isEmpty()) return "没有填写来源表，判断不了和别的指标是不是同一份数据";
        if (s.plugin() == null) return "绑定的数据源不可用";
        return null;
    }

    // ================================================================== 取数

    /**
     * 按维度取数。q = {metrics:[{id}] 或 [id], dims:[字段名 / __date]（交叉表是行维度 + 列维度）, levels?:[[dims 下标]]（第一项是明细，
     * 后面是小计 / 总计）, range:{mode: recent, days, end: yesterday|today} 或 {mode: fixed, start, end},
     * filters?:[{field, op, values}]（维度筛选，放进 SQL）, maxRows?}
     * 返回 {metrics:[{id, key, name, unit, type}], dims:[{field, label}], levels:[{dims, rows, truncated}], range:{start, end},
     * dataLabel, sqls, errors:[{metric, error}], notes, masked}
     */
    public ObjectNode query(String spaceId, JsonNode q) {
        BizException.check(q != null && q.isObject(), "请求体格式错误");
        List<Long> ids = new ArrayList<>();
        for (JsonNode n : q.path("metrics")) {
            long id = n.isObject() ? n.path("id").asLong(0) : n.asLong(0);
            if (id > 0 && !ids.contains(id)) ids.add(id);
        }
        BizException.check(!ids.isEmpty(), "还没有放指标：从指标库里拖一个派生指标或复合指标进来");
        BizException.check(ids.size() <= MAX_METRICS, "一个组件最多放 " + MAX_METRICS + " 个指标");
        Map<Long, MetricDef> byId = new HashMap<>();
        for (MetricDef m : metricMapper.selectBatchIds(ids)) {
            if (spaceId.equals(m.getSpaceId())) byId.put(m.getId(), m);
        }
        List<MetricDef> ms = new ArrayList<>();
        for (Long id : ids) {
            MetricDef m = byId.get(id);
            BizException.check(m != null, "组件里有指标已经被删除了，在组件设置里把它移掉再试");
            BizException.check(!"disabled".equals(m.getStatus()), "指标「" + m.getName() + "」已停用，在组件设置里把它移掉再试");
            ms.add(m);
        }
        Ctx ctx = ctx(spaceId, ms);
        DataScope s0 = ctx.scope(ms.get(0));
        for (MetricDef m : ms) {
            DataScope s = ctx.scope(m);
            String reason = unusable(m, s);
            if (reason != null) throw new BizException("指标「" + m.getName() + "」" + reason);
            if (!s.key().equals(s0.key())) {
                throw new BizException("「" + m.getName() + "」和「" + ms.get(0).getName() + "」不是同一份数据（" + ctx.dataLabel(s) + " / "
                        + ctx.dataLabel(s0) + "）：同一个组件里只能放同一数据源、同一来源表的指标");
            }
        }

        // 维度：都要是每个指标都有的维度
        List<String> dims = new ArrayList<>();
        for (JsonNode n : q.path("dims")) {
            String f = (n.isObject() ? n.path("field").asText("") : n.asText("")).trim();
            if (!DATE_DIM.equals(f)) f = f.toLowerCase();
            if (f.isEmpty()) continue;
            BizException.check(DATE_DIM.equals(f) || IDENT.matcher(f).matches(), "维度只能是字段名：" + cut(f, 40));
            BizException.check(!dims.contains(f), "同一个维度不能放两次");
            dims.add(f);
        }
        BizException.check(dims.size() <= MAX_DIMS, "一个组件最多放 " + MAX_DIMS + " 个维度");
        for (String f : dims) {
            if (DATE_DIM.equals(f)) continue;
            for (MetricDef m : ms) {
                if (!dimFields(m).contains(f)) {
                    throw new BizException("指标「" + m.getName() + "」没有维度「" + ctx.label(s0, f) + "」：同一个组件里的维度必须是所有指标都有的维度");
                }
            }
        }
        // 所有指标都有的维度
        Set<String> common = new HashSet<>(dimFields(ms.get(0)));
        for (MetricDef m : ms) common.retainAll(dimFields(m));

        // 维度筛选：只认所有指标都有的维度（和日期）
        ArrayNode filters = Json.arr();
        for (JsonNode f : q.path("filters")) {
            if (filters.size() >= 20) break;
            String field = f.path("field").asText("").trim();
            if (!DATE_DIM.equals(field)) field = field.toLowerCase();
            String op = f.path("op").asText("");
            if (!FILTER_OPS.contains(op) || !(DATE_DIM.equals(field) || common.contains(field))) continue;
            ArrayNode vals = Json.arr();
            for (JsonNode v : f.path("values")) {
                if (vals.size() >= 200) break;
                String s = v.asText("");
                if (!s.isEmpty()) vals.add(cut(s, 200));
            }
            filters.add(Json.obj().put("field", field).put("op", op).set("values", vals));
        }

        // 小计 / 总计的层级
        ArrayNode levels = Json.arr();
        for (JsonNode lv : q.path("levels")) {
            if (levels.size() >= 8 || !lv.isArray()) continue;
            ArrayNode one = Json.arr();
            for (JsonNode i : lv) {
                int k = i.asInt(-1);
                if (k >= 0 && k < dims.size()) one.add(k);
            }
            levels.add(one);
        }
        if (levels.isEmpty()) {
            ArrayNode all = Json.arr();
            for (int i = 0; i < dims.size(); i++) all.add(i);
            levels.add(all);
        }

        LocalDate[] range = range(q.path("range"));
        // 报表里查看指标也算用到了它（低频指标清理据此重新计时）；一小时内只记一次
        LocalDateTime hourAgo = LocalDateTime.now().minusHours(1);
        for (MetricDef m : ms) {
            if (m.getLastUsedAt() == null || m.getLastUsedAt().isBefore(hourAgo)) metricService.markUsed(m.getId());
        }

        ObjectNode req = Json.obj();
        req.set("server", mcpService.executorSpec(s0.plugin()));
        ArrayNode mm = Json.arr();
        for (MetricDef m : ms) {
            mm.add(Json.obj().put("key", "m" + m.getId()).put("name", m.getName()).put("caliber_sql", m.getCaliberSql())
                    .put("time_column", m.getTimeColumn()).set("source_tables", m.getSourceTables() == null ? Json.arr() : m.getSourceTables()));
        }
        req.set("metrics", mm);
        req.set("dims", Json.arr(dims));
        req.set("filters", filters);
        req.put("start", range[0].toString());
        req.put("end", range[1].toString());
        String kind = ctx.timeKind(s0, ms.get(0).getTimeColumn());
        if (kind != null) req.put("time_kind", kind);
        req.set("levels", levels);
        req.set("harness", harnessService.payload(spaceId, UserContext.userId(), UserContext.roleCode(), UserContext.perms()));
        req.set("user", userNode(spaceId));
        req.put("max_rows", Math.max(1, Math.min(5000, q.path("maxRows").asInt(2000))));
        JsonNode r = executor.post("/metrics/breakdown", req, 180);
        BizException.check(r.path("ok").asBoolean(false), "取数失败：" + r.path("error").asText("未知错误"));

        ObjectNode out = Json.obj();
        ArrayNode mo = Json.arr();
        for (MetricDef m : ms) {
            mo.add(Json.obj().put("id", m.getId()).put("key", "m" + m.getId()).put("name", m.getName()).put("unit", m.getUnit())
                    .put("type", m.getMetricType()));
        }
        out.set("metrics", mo);
        ArrayNode dn = Json.arr();
        for (String f : dims) dn.add(Json.obj().put("field", f).put("label", DATE_DIM.equals(f) ? "日期" : ctx.label(s0, f)));
        out.set("dims", dn);
        out.set("levels", r.path("levels").isArray() ? r.get("levels") : Json.arr());
        out.set("range", Json.obj().put("start", range[0].toString()).put("end", range[1].toString()));
        out.put("dataLabel", ctx.dataLabel(s0));
        out.set("sqls", r.path("sqls").isArray() ? r.get("sqls") : Json.arr());
        out.set("errors", r.path("errors").isArray() ? r.get("errors") : Json.arr());
        out.set("notes", r.path("notes").isArray() ? r.get("notes") : Json.arr());
        out.set("masked", r.path("masked").isArray() ? r.get("masked") : Json.arr());
        return out;
    }

    /** 时间范围：最近 N 天（截至昨天 / 今天），或固定的起止日期；最长一年 */
    public LocalDate[] range(JsonNode r) {
        LocalDate today = LocalDate.now(ZoneId.of(props.getTimezone()));
        if ("fixed".equals(r.path("mode").asText())) {
            String a = r.path("start").asText(""), b = r.path("end").asText("");
            BizException.check(DAY.matcher(a).matches() && DAY.matcher(b).matches(), "请选择开始和结束日期");
            LocalDate s, e;
            try {
                s = LocalDate.parse(a);
                e = LocalDate.parse(b);
            } catch (Exception ex) {
                throw new BizException("日期格式不对：" + a + " ~ " + b);
            }
            BizException.check(!s.isAfter(e), "开始日期不能晚于结束日期");
            BizException.check(ChronoUnit.DAYS.between(s, e) < 366, "时间范围最长一年");
            return new LocalDate[]{s, e};
        }
        int days = Math.max(1, Math.min(366, r.path("days").asInt(7)));
        LocalDate end = "today".equals(r.path("end").asText()) ? today : today.minusDays(1);
        return new LocalDate[]{end.minusDays(days - 1), end};
    }

    // ================================================================== 报表里的文字摘要（AI 总结、对外 AI 读取）

    /**
     * 一个指标组件的文字摘要：时间范围、指标、维度，再加上取到的数据（最多 30 行，按「维度… | 指标…」排）。
     * 和打开报表时默认看到的一致：带上组件自己的过滤、所在 Tab 页的筛选、绑定了它的报表筛选器的默认值
     * （绑定「数据时间」的日期筛选器替换时间范围）。以当前用户身份取数；取不到时说明原因。
     */
    public String digest(String spaceId, JsonNode item, JsonNode config) {
        JsonNode opts = item.path("options");
        JsonNode q = opts.path("query");
        StringBuilder sb = new StringBuilder();
        List<String> names = new ArrayList<>();
        for (JsonNode m : q.path("metrics")) names.add(m.path("name").asText("指标"));
        List<String> dimLabels = new ArrayList<>();
        ArrayNode dims = Json.arr();
        for (String key : List.of("dims", "colDims")) {
            for (JsonNode d : q.path(key)) {
                dims.add(d.path("field").asText(""));
                dimLabels.add(d.path("label").asText(d.path("field").asText("")));
            }
        }
        sb.append("指标图表（").append(chartName(item.path("chartType").asText("bar"))).append("）：指标 ").append(String.join("、", names));
        if (!dimLabels.isEmpty()) sb.append("，按 ").append(String.join("、", dimLabels));

        LocalDate today = LocalDate.now(ZoneId.of(props.getTimezone()));
        ArrayNode conds = Json.arr();
        opts.path("filters").forEach(conds::add);
        JsonNode tab = tabOf(item, config);
        if (tab != null) tab.path("filters").forEach(conds::add);
        JsonNode range = q.path("range");
        List<String> notes = new ArrayList<>();
        for (ReportFilters.Bound b : ReportFilters.bound(item, config)) {
            if (b.isRange()) range = ReportFilters.metricRange(b.def(), today);
            else conds.add(ReportFilters.cond(b, today));
            notes.add(b.describe(today));
        }
        if (!notes.isEmpty()) sb.append("（").append(String.join("；", notes)).append("）");
        try {
            ObjectNode req = Json.obj();
            req.set("metrics", q.path("metrics"));
            req.set("dims", dims);
            req.set("range", range);
            req.set("filters", serverFilters(q, conds));
            req.put("maxRows", 200);
            ObjectNode r = query(spaceId, req);
            sb.append("，").append(r.path("range").path("start").asText()).append(" ~ ").append(r.path("range").path("end").asText()).append("\n");
            List<String> head = new ArrayList<>(dimLabels);
            for (JsonNode m : r.path("metrics")) head.add(m.path("name").asText() + (blank(m.path("unit").asText("")) ? "" : "（" + m.path("unit").asText() + "）"));
            sb.append(String.join(" | ", head)).append("\n");
            // 落在指标上的条件（数值）：在取到的结果上过滤，和页面一致
            Set<String> dimNames = new HashSet<>(dimLabels);
            for (JsonNode d : r.path("dims")) {
                dimNames.add(d.path("label").asText(""));
                dimNames.add(d.path("field").asText(""));
            }
            List<String> metricNames = new ArrayList<>();
            for (JsonNode m : r.path("metrics")) metricNames.add(m.path("name").asText(""));
            List<Map.Entry<Integer, JsonNode>> valueConds = new ArrayList<>();
            for (JsonNode c : conds) {
                String f = c.path("field").asText("");
                int k = dimNames.contains(f) ? -1 : metricNames.indexOf(f);
                if (k >= 0) valueConds.add(Map.entry(k, c));
            }
            int nd = r.path("dims").size();
            List<JsonNode> rows = new ArrayList<>();
            for (JsonNode row : r.path("levels").path(0).path("rows")) {
                boolean ok = true;
                for (Map.Entry<Integer, JsonNode> e : valueConds) {
                    if (!ReportFilters.testValue(row.get(nd + e.getKey()), e.getValue())) {
                        ok = false;
                        break;
                    }
                }
                if (ok) rows.add(row);
            }
            int n = 0;
            for (JsonNode row : rows) {
                if (n++ >= 30) {
                    sb.append("……共 ").append(rows.size()).append(" 行\n");
                    break;
                }
                List<String> cells = new ArrayList<>();
                for (JsonNode c : row) cells.add(c.isNull() ? "-" : c.asText());
                sb.append(String.join(" | ", cells)).append("\n");
            }
            for (JsonNode e : r.path("errors")) sb.append("（").append(e.path("metric").asText()).append(" 取数失败：").append(cut(e.path("error").asText(), 120)).append("）\n");
        } catch (BizException e) {
            sb.append("\n（这个组件现在取不到数：").append(cut(e.getMessage(), 200)).append("）");
        }
        return sb.toString().trim();
    }

    private static String chartName(String t) {
        return switch (t) {
            case "line" -> "折线图";
            case "pie" -> "饼图";
            case "detail" -> "明细表";
            case "pivot" -> "交叉表";
            default -> "柱状图";
        };
    }

    /** 组件所在的 Tab 页（分了页时；找不到页的组件算第一页） */
    private static JsonNode tabOf(JsonNode item, JsonNode config) {
        JsonNode tabs = config == null ? null : config.path("tabs");
        if (tabs == null || !tabs.isArray() || tabs.size() < 2) return null;
        String tid = item.path("tab").asText("");
        for (JsonNode t : tabs) if (t.path("id").asText("").equals(tid)) return t;
        return tabs.get(0);
    }

    /**
     * 组件的过滤器（字段写的是维度名称，和页面上一致）里落在维度上的条件 → 放进 SQL 的维度筛选；落在指标上的条件在结果上过滤。
     * 报表筛选器的「介于」「日期区间」拆成大于等于 + 小于等于；多选的值（values）逐个精确匹配。
     * 与前端 report.ts 的 metricServerFilters 对应。
     */
    public static ArrayNode serverFilters(JsonNode q, JsonNode conds) {
        Map<String, String> byName = new LinkedHashMap<>();
        for (String key : List.of("dims", "colDims")) {
            for (JsonNode d : q.path(key)) {
                String f = d.path("field").asText("");
                if (f.isEmpty()) continue;
                byName.putIfAbsent(d.path("label").asText(f), f);
                byName.putIfAbsent(f, f);
            }
        }
        ArrayNode out = Json.arr();
        if (conds == null || !conds.isArray()) return out;
        for (JsonNode c : conds) {
            String field = byName.get(c.path("field").asText(""));
            String op = c.path("op").asText("");
            if (field == null) continue;
            String v = c.path("value").asText("");
            if ("between".equals(op) || "daterange".equals(op)) {
                int i = v.indexOf('~');
                String a = (i < 0 ? v : v.substring(0, i)).trim(), b = i < 0 ? "" : v.substring(i + 1).trim();
                if (!a.isEmpty()) out.add(Json.obj().put("field", field).put("op", ">=").set("values", Json.arr(List.of(a))));
                if (!b.isEmpty()) out.add(Json.obj().put("field", field).put("op", "<=").set("values", Json.arr(List.of(b))));
                continue;
            }
            if (!FILTER_OPS.contains(op)) continue;
            ArrayNode vals = Json.arr();
            if ("in".equals(op) || "notin".equals(op)) {
                if (c.path("values").isArray() && c.path("values").size() > 0) {
                    for (JsonNode x : c.get("values")) if (!x.asText("").isBlank()) vals.add(x.asText().trim());
                } else {
                    for (String s : v.split("[,，、;；\\n]")) if (!s.isBlank()) vals.add(s.trim());
                }
            } else if (!v.isEmpty()) {
                vals.add(v.trim());
            }
            out.add(Json.obj().put("field", field).put("op", op).set("values", vals));
        }
        return out;
    }

    // ================================================================== 保存报表时规整组件里的 query

    /**
     * 只做结构规整（不校验指标类型、数据是否相同——取数时再校验，指标被改了也不会让报表存不了）：
     * {metrics:[{id, code, name, unit, type}]（最多 6 个）, dims:[{field, label}], colDims:[{field, label}]（交叉表的列维度，最多 1 个）,
     * range:{mode: recent, days, end} | {mode: fixed, start, end}, totals?}
     */
    public static ObjectNode sanitizeQuery(JsonNode q) {
        ObjectNode o = Json.obj();
        if (q == null || !q.isObject()) return o;
        ArrayNode ms = Json.arr();
        Set<Long> seen = new HashSet<>();
        for (JsonNode n : q.path("metrics")) {
            long id = n.path("id").asLong(0);
            if (id <= 0 || !seen.add(id) || ms.size() >= MAX_METRICS) continue;
            ObjectNode x = Json.obj().put("id", id);
            for (String k : List.of("code", "name", "unit", "type")) {
                String v = n.path(k).asText("");
                if (!v.isBlank()) x.put(k, cut(v.trim(), k.equals("name") ? 128 : 64));
            }
            ms.add(x);
        }
        o.set("metrics", ms);
        Set<String> used = new HashSet<>();
        o.set("dims", dimRefs(q.path("dims"), MAX_DIMS, used));
        ArrayNode cols = dimRefs(q.path("colDims"), 1, used);
        if (cols.size() > 0) o.set("colDims", cols);
        JsonNode r = q.path("range");
        ObjectNode rr = Json.obj();
        if ("fixed".equals(r.path("mode").asText())) {
            rr.put("mode", "fixed");
            String a = r.path("start").asText(""), b = r.path("end").asText("");
            if (DAY.matcher(a).matches()) rr.put("start", a);
            if (DAY.matcher(b).matches()) rr.put("end", b);
        } else {
            rr.put("mode", "recent");
            rr.put("days", Math.max(1, Math.min(366, r.path("days").asInt(7))));
            rr.put("end", "today".equals(r.path("end").asText()) ? "today" : "yesterday");
        }
        o.set("range", rr);
        if (q.path("totals").isBoolean()) o.put("totals", q.get("totals").asBoolean());
        return o;
    }

    private static ArrayNode dimRefs(JsonNode arr, int max, Set<String> used) {
        ArrayNode out = Json.arr();
        if (arr == null || !arr.isArray()) return out;
        for (JsonNode d : arr) {
            if (out.size() >= max) break;
            String f = d.path("field").asText("").trim();
            if (!DATE_DIM.equals(f)) f = f.toLowerCase();
            if (!(DATE_DIM.equals(f) || IDENT.matcher(f).matches()) || !used.add(f)) continue;
            ObjectNode x = Json.obj().put("field", f);
            String label = d.path("label").asText("").trim();
            if (!label.isEmpty()) x.put("label", cut(label, 64));
            out.add(x);
        }
        return out;
    }

    // ================================================================== 辅助

    /** 指标的维度字段（小写；「表.字段」只取字段名） */
    private static Set<String> dimFields(MetricDef m) {
        Set<String> out = new LinkedHashSet<>();
        if (m.getDimensions() == null || !m.getDimensions().isArray()) return out;
        for (JsonNode d : m.getDimensions()) {
            String f = (d.isObject() ? d.path("name").asText(d.path("field").asText("")) : d.asText("")).trim();
            if (f.contains(".")) f = f.substring(f.lastIndexOf('.') + 1);
            f = f.toLowerCase();
            if (IDENT.matcher(f).matches()) out.add(f);
        }
        return out;
    }

    private static List<String> tables(MetricDef m) {
        Set<String> out = new java.util.TreeSet<>();
        if (m.getSourceTables() != null && m.getSourceTables().isArray()) {
            for (JsonNode t : m.getSourceTables()) {
                String s = t.asText("").trim().toLowerCase().replace("`", "");
                if (!s.isEmpty()) out.add(s);
            }
        }
        return new ArrayList<>(out);
    }

    /** 一次请求里要用到的数据源和表结构（字段类型、注释） */
    private final class Ctx {
        final Map<Long, ToolPlugin> plugins = new HashMap<>();
        ToolPlugin def;
        /** 数据源 id|库.表（小写）→ 字段名（小写）→ [类型, 注释] */
        final Map<String, Map<String, String[]>> cols = new HashMap<>();
        final Map<String, String> tableComment = new HashMap<>();

        DataScope scope(MetricDef m) {
            ToolPlugin p = m.getPluginId() != null && plugins.containsKey(m.getPluginId()) ? plugins.get(m.getPluginId()) : def;
            List<String> ts = tables(m);
            return new DataScope((p == null ? "none" : String.valueOf(p.getId())) + "|" + String.join(",", ts), p, ts);
        }

        private String[] column(DataScope s, String field) {
            for (String t : s.tables()) {
                Map<String, String[]> c = cols.get((s.plugin() == null ? "" : s.plugin().getId()) + "|" + t);
                if (c != null && c.containsKey(field)) return c.get(field);
            }
            return null;
        }

        /** 维度的显示名：字段注释的第一句（去掉末尾的 name / code）；没有注释时用字段名 */
        String label(DataScope s, String field) {
            if (DATE_DIM.equals(field)) return "日期";
            String[] c = column(s, field);
            String comment = c == null ? "" : c[1];
            if (blank(comment)) return field;
            String head = comment.trim().split("[，,；;（(：:、\\s]", 2)[0].replaceAll("(?i)(name|code|id)$", "").trim();
            return head.isEmpty() ? field : cut(head, 16);
        }

        /** 时间字段的类型：date / datetime / int / string；表结构里没有时返回 null（执行器自己去查） */
        String timeKind(DataScope s, String timeColumn) {
            String tc = timeColumn == null ? "" : timeColumn.trim().toLowerCase();
            if (tc.contains(".")) tc = tc.substring(tc.lastIndexOf('.') + 1);
            String[] c = column(s, tc);
            if (c == null) return null;
            String t = c[0].toLowerCase();
            if (t.contains("datetime") || t.contains("timestamp")) return "datetime";
            if (t.contains("date")) return "date";
            if (t.contains("int") || t.contains("decimal") || t.contains("numeric")) return "int";
            return "string";
        }

        /** 数据的显示名：表注释（表名）；多张表用顿号连起来 */
        String dataLabel(DataScope s) {
            if (s.tables().isEmpty()) return "（没有来源表）";
            List<String> parts = new ArrayList<>();
            for (String t : s.tables()) {
                String c = tableComment.get((s.plugin() == null ? "" : s.plugin().getId()) + "|" + t);
                String name = t.contains(".") ? t.substring(t.indexOf('.') + 1) : t;
                parts.add(blank(c) ? t : cut(c.trim(), 24) + "（" + name + "）");
            }
            return String.join("、", parts);
        }
    }

    private Ctx ctx(String spaceId, Collection<MetricDef> ms) {
        Ctx c = new Ctx();
        for (ToolPlugin p : mcpService.list(spaceId)) c.plugins.put(p.getId(), p);
        c.def = mcpService.defaultServer(spaceId);
        Set<String> names = new HashSet<>();
        for (MetricDef m : ms) {
            for (String t : tables(m)) names.add(t.contains(".") ? t.substring(t.indexOf('.') + 1) : t);
        }
        if (!names.isEmpty()) {
            for (TableMeta tm : tableMetaMapper.selectList(new LambdaQueryWrapper<TableMeta>().eq(TableMeta::getSpaceId, spaceId)
                    .in(TableMeta::getTableName, names))) {
                String db = tm.getDbName() == null ? "" : tm.getDbName().toLowerCase();
                String k = tm.getPluginId() + "|" + (db.isEmpty() ? "" : db + ".") + tm.getTableName().toLowerCase();
                Map<String, String[]> m = new HashMap<>();
                if (tm.getColumnsJson() != null && tm.getColumnsJson().isArray()) {
                    for (JsonNode col : tm.getColumnsJson()) {
                        m.put(col.path("name").asText("").toLowerCase(), new String[]{col.path("type").asText(""), col.path("comment").asText("")});
                    }
                }
                c.cols.put(k, m);
                if (!blank(tm.getTableComment())) c.tableComment.put(k, tm.getTableComment());
            }
        }
        return c;
    }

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

    public static String typeName(String t) {
        return TYPE_NAME.getOrDefault(Objects.toString(t, ""), "指标");
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String cut(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
