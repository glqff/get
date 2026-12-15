package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.PageResult;
import com.get.common.R;
import com.get.entity.Agent;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.MetricDefMapper;
import com.get.service.AgentService;
import com.get.service.ExecutorClient;
import com.get.service.HarnessService;
import com.get.service.IndexService;
import com.get.service.McpService;
import com.get.service.MetricService;
import com.get.service.ModelService;
import com.get.service.SpaceService;
import com.get.service.UsageRecorder;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 指标元数据：全部可编辑；支持 AI 读取 SQL 后自动登记（先返回草稿，用户确认/修改后再批量保存）。
 * 问数时指标库里没有的指标由主 Agent 自动生成，经 MetricService.registerDraft 落库（source=ai_generated）。
 */
@RestController
@RequestMapping("/api/metrics")
@RequiredArgsConstructor
public class MetricController {
    private static final Set<String> STATUSES = Set.of("active", "draft", "disabled");
    private static final Set<String> SOURCES = Set.of("manual", "sql_import", "ai_generated", "ai_auto");
    /** 批量登记时的保存顺序：被依赖的先登记（原子 → 派生 → 复合） */
    private static final Map<String, Integer> TYPE_ORDER = Map.of("atomic", 0, "derived", 1, "composite", 2);

    private final MetricDefMapper metricMapper;
    private final MetricService metricService;
    private final McpService mcpService;
    private final ModelService modelService;
    private final AgentService agentService;
    private final HarnessService harnessService;
    private final IndexService indexService;
    private final SpaceService spaceService;
    private final UsageRecorder usageRecorder;
    private final ExecutorClient executor;

    // ------------------------------------------------------------------ 列表 / CRUD

    @GetMapping
    @RequirePerm(Perm.METRIC_VIEW)
    public R<PageResult<MetricDef>> list(@RequestParam(defaultValue = "") String q,
                                         @RequestParam(required = false) String domain,
                                         @RequestParam(required = false) String type,
                                         @RequestParam(required = false) String status,
                                         @RequestParam(required = false) String source,
                                         @RequestParam(required = false) Long pluginId,
                                         @RequestParam(defaultValue = "1") long page,
                                         @RequestParam(defaultValue = "20") long size) {
        LambdaQueryWrapper<MetricDef> w = new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, UserContext.spaceId());
        if (!q.isBlank()) {
            String kw = q.trim();
            w.and(x -> x.like(MetricDef::getName, kw).or().like(MetricDef::getCode, kw).or().like(MetricDef::getCaliber, kw));
        }
        if (notBlank(domain)) w.eq(MetricDef::getDomain, domain);
        if (notBlank(type)) w.eq(MetricDef::getMetricType, type);
        if (notBlank(status)) w.eq(MetricDef::getStatus, status);
        if (notBlank(source)) w.eq(MetricDef::getSource, source);
        if (pluginId != null) {
            // 按实际使用的数据源筛：没指定数据源的指标用空间默认数据源
            var def = mcpService.defaultServer(UserContext.spaceId());
            if (def != null && def.getId().equals(pluginId)) w.and(x -> x.eq(MetricDef::getPluginId, pluginId).or().isNull(MetricDef::getPluginId));
            else w.eq(MetricDef::getPluginId, pluginId);
        }
        w.orderByDesc(MetricDef::getUpdatedAt).orderByDesc(MetricDef::getId);
        Page<MetricDef> p = metricMapper.selectPage(new Page<MetricDef>(Math.max(1, page), Math.max(1, Math.min(size, 200))), w);
        return R.ok(PageResult.of(p));
    }

    @GetMapping("/{id}")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<MetricDef> get(@PathVariable Long id) {
        return R.ok(metricService.get(UserContext.spaceId(), id));
    }

    @PostMapping
    @RequirePerm(Perm.METRIC_EDIT)
    public R<MetricDef> create(@RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        checkPlugin(spaceId, body);
        MetricDef in = fromBody(body);
        in.setId(null);
        String source = str(body, "source");
        in.setSource(source != null && SOURCES.contains(source) ? source : "manual");
        return R.ok(metricService.save(spaceId, in, UserContext.userId(), true));
    }

    /** 更新：未出现在请求体里的字段保持原值（编码不可修改） */
    @PutMapping("/{id}")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<MetricDef> update(@PathVariable Long id, @RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        BizException.check(body != null && body.isObject(), "请求体格式错误");
        MetricDef cur = metricService.get(spaceId, id);
        checkPlugin(spaceId, body);
        ObjectNode merged = (ObjectNode) Json.tree(cur);
        merged.setAll((ObjectNode) body);
        MetricDef in = fromBody(merged);
        in.setId(id);
        return R.ok(metricService.save(spaceId, in, UserContext.userId(), true));
    }

    /** 指标血缘：上游的原子指标、数据表，下游用到它的派生 / 复合指标 */
    @GetMapping("/{id}/lineage")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<ObjectNode> lineage(@PathVariable Long id) {
        return R.ok(metricService.lineage(UserContext.spaceId(), id));
    }

    @DeleteMapping("/{id}")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<Void> delete(@PathVariable Long id) {
        metricService.delete(metricService.get(UserContext.spaceId(), id));
        return R.ok();
    }

    // ------------------------------------------------------------------ AI 读取 SQL 自动登记

    /** AI 读取 SQL → 指标草稿（不落库）。前端展示草稿，用户确认/修改后调用 /batch 保存。 */
    @PostMapping("/ai-register")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<ObjectNode> aiRegister(@RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        String sql = body.path("sql").asText("");
        BizException.check(!sql.isBlank(), "请粘贴要登记的 SQL");
        BizException.check(sql.length() <= 60000, "SQL 过长（上限 6 万字符），请拆分后再登记");
        Long pluginId = body.hasNonNull("pluginId") ? body.get("pluginId").asLong() : null;
        ToolPlugin p = pluginId != null && pluginId > 0 ? mcpService.get(spaceId, pluginId) : mcpService.defaultServer(spaceId);

        Agent main = agentService.main(spaceId);
        JsonNode spec = modelService.specs(spaceId, main.getModelRef()).get(0);
        ObjectNode req = Json.obj();
        req.set("model", spec);
        req.put("sql", sql);
        req.put("ds_type", McpService.sqlDialect(p));
        String hint = body.path("hint").asText("");
        if (!hint.isBlank()) req.put("hint", hint);
        ArrayNode existing = Json.arr();
        // 带上类型：模型要从里面找依赖（派生指标基于的原子指标、复合指标用到的派生指标）
        List<MetricDef> known = metricMapper.selectList(new LambdaQueryWrapper<MetricDef>()
                .select(MetricDef::getId, MetricDef::getCode, MetricDef::getName, MetricDef::getMetricType)
                .eq(MetricDef::getSpaceId, spaceId).orderByDesc(MetricDef::getUseCount).last("limit 400"));
        for (MetricDef m : known) {
            existing.add(Json.obj().put("code", m.getCode()).put("name", m.getName()).put("metric_type", m.getMetricType()));
        }
        req.set("existing", existing);

        long t0 = System.currentTimeMillis();
        JsonNode resp = executor.post("/metrics/extract", req, 300);
        long dur = System.currentTimeMillis() - t0;
        usageRecorder.record(spaceId, main.getId(), null, null, UserContext.userId(), "api", "metric_register",
                spec.path("ref").asText(null), resp.path("usage"), dur, "success", null, null);

        ArrayNode drafts = Json.arr();
        List<JsonNode> raw = new ArrayList<>();
        resp.path("metrics").forEach(raw::add);
        Map<Integer, Integer> toDraft = new HashMap<>();  // 执行器结果里的下标 → 草稿下标
        for (int i = 0; i < raw.size(); i++) {
            JsonNode d = raw.get(i);
            String name = str(d, "name");
            if (name == null) continue;
            toDraft.put(i, drafts.size());
            ObjectNode o = Json.obj();
            o.put("name", name);
            String code = str(d, "code");
            o.put("code", code != null && code.matches("^[A-Za-z][A-Za-z0-9_]{1,62}$") ? code : null);
            o.put("metricType", orDefault(str(d, "metric_type", "metricType"), "atomic"));
            o.put("unit", str(d, "unit"));
            o.put("period", orDefault(str(d, "period"), "day"));
            o.put("domain", str(d, "domain"));
            o.put("securityLevel", orDefault(str(d, "security_level", "securityLevel"), "L1"));
            o.set("dimensions", list(d, "dimensions"));
            o.set("sourceTables", list(d, "source_tables", "sourceTables"));
            o.put("caliber", str(d, "caliber"));
            o.put("caliberSql", str(d, "caliber_sql", "caliberSql"));
            o.put("timeColumn", str(d, "time_column", "timeColumn"));
            o.set("synonyms", list(d, "synonyms"));
            if (p == null) o.putNull("pluginId");
            else o.put("pluginId", p.getId());
            o.put("status", "active");
            o.put("source", "sql_import");
            // 与已有指标重名/重码时给出提示，由用户决定是否仍然登记（重码会保存失败，需改编码）
            MetricDef dup = metricService.byCode(spaceId, o.path("code").asText(null));
            if (dup == null) {
                dup = metricMapper.selectOne(new LambdaQueryWrapper<MetricDef>()
                        .select(MetricDef::getId, MetricDef::getCode, MetricDef::getName)
                        .eq(MetricDef::getSpaceId, spaceId).eq(MetricDef::getName, name).last("limit 1"));
            }
            if (dup != null) {
                o.put("existsId", dup.getId());
                o.put("existsCode", dup.getCode());
            }
            drafts.add(o);
        }
        // 依赖（指标血缘）：模型给的引用换成草稿上能显示的样子，只留类型对得上的
        for (int i = 0; i < raw.size(); i++) {
            Integer self = toDraft.get(i);
            if (self == null) continue;
            ObjectNode o = (ObjectNode) drafts.get(self);
            o.set("deps", draftDeps(spaceId, o.path("metricType").asText("atomic"), raw.get(i).path("depends_on"), toDraft, drafts, self));
        }
        ObjectNode out = Json.obj();
        out.set("metrics", drafts);
        out.set("usage", resp.path("usage").isObject() ? resp.get("usage") : Json.obj());
        if (resp.hasNonNull("notes")) out.set("notes", resp.get("notes"));
        return R.ok(out);
    }

    /**
     * 草稿上的依赖：已有指标 {ref:"m:id", id, code, name, metricType}；本次识别的其他指标 {ref:"d:下标", index, name}。
     * 只留类型对得上的：派生指标基于原子指标（最多 1 个），复合指标依赖派生指标。
     */
    private ArrayNode draftDeps(String spaceId, String type, JsonNode refs, Map<Integer, Integer> toDraft, ArrayNode drafts, int self) {
        ArrayNode out = Json.arr();
        String need = "derived".equals(type) ? "atomic" : "composite".equals(type) ? "derived" : null;
        if (need == null || refs == null || !refs.isArray()) return out;
        Set<String> seen = new HashSet<>();
        for (JsonNode r : refs) {
            if ("derived".equals(type) && out.size() >= 1) break;
            if (r.hasNonNull("code")) {
                MetricDef hit = metricService.byCode(spaceId, r.get("code").asText());
                if (hit == null || !need.equals(hit.getMetricType()) || !seen.add("m:" + hit.getId())) continue;
                out.add(Json.obj().put("ref", "m:" + hit.getId()).put("id", hit.getId()).put("code", hit.getCode())
                        .put("name", hit.getName()).put("metricType", hit.getMetricType()));
            } else if (r.has("index")) {
                Integer di = toDraft.get(r.get("index").asInt(-1));
                if (di == null || di == self || !need.equals(drafts.get(di).path("metricType").asText()) || !seen.add("d:" + di)) continue;
                out.add(Json.obj().put("ref", "d:" + di).put("index", di).put("name", drafts.get(di).path("name").asText()));
            }
        }
        return out;
    }

    /**
     * 批量登记（确认 AI 草稿后调用）；单个失败不影响其余。
     * 每条可带 dependsOn（已有指标 id）和 dependsOnBatch（同一批里其他指标的下标）；按 原子 → 派生 → 复合 的顺序保存，
     * 被依赖的先登记好再填进去。依赖按宽松规则校验（类型不对的丢掉）。返回的 saved / failed 都带 batchIndex（在请求里的下标）。
     */
    @PostMapping("/batch")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<ObjectNode> batch(@RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        Long userId = UserContext.userId();
        JsonNode list = body.path("metrics");
        BizException.check(list.isArray() && list.size() > 0, "没有要登记的指标");
        BizException.check(list.size() <= 200, "一次最多登记 200 个指标");
        String src = body.path("source").asText("sql_import");
        String source = SOURCES.contains(src) ? src : "sql_import";
        List<JsonNode> items = new ArrayList<>();
        list.forEach(items::add);
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) order.add(i);
        order.sort(Comparator.comparingInt(i -> TYPE_ORDER.getOrDefault(orDefault(str(items.get(i), "metricType", "metric_type"), "atomic"), 0)));
        Map<Integer, Long> savedIds = new HashMap<>();
        Map<Integer, ObjectNode> results = new TreeMap<>();
        for (int i : order) {
            JsonNode n = items.get(i);
            String name = n.path("name").asText("");
            try {
                checkPlugin(spaceId, n);
                MetricDef m = fromBody(n);
                m.setId(null);
                m.setSource(source);
                JsonNode batchDeps = n.path("dependsOnBatch");
                if (batchDeps.isArray() && batchDeps.size() > 0) {
                    ArrayNode deps = m.getDependsOn() != null && m.getDependsOn().isArray() ? (ArrayNode) m.getDependsOn().deepCopy() : Json.arr();
                    for (JsonNode x : batchDeps) {
                        int j = x.asInt(-1);
                        if (j < 0 || j >= items.size() || j == i) continue;
                        Long id = savedIds.get(j);
                        // 那一条没登记成功（比如编码已存在）：按它的编码找已有指标
                        if (id == null) {
                            MetricDef hit = metricService.byCode(spaceId, str(items.get(j), "code"));
                            if (hit != null) id = hit.getId();
                        }
                        if (id != null) deps.add(id);
                    }
                    m.setDependsOn(deps);
                }
                MetricDef s = metricService.save(spaceId, m, userId);
                savedIds.put(i, s.getId());
                ObjectNode t = (ObjectNode) Json.tree(s);
                t.put("batchIndex", i);
                results.put(i, t);
            } catch (Exception e) {
                results.put(i, Json.obj().put("name", name).put("error", e.getMessage() == null ? e.toString() : e.getMessage())
                        .put("batchIndex", i).put("failed", true));
            }
        }
        ArrayNode saved = Json.arr();
        ArrayNode failed = Json.arr();
        for (ObjectNode r : results.values()) {
            if (r.path("failed").asBoolean(false)) {
                r.remove("failed");
                failed.add(r);
            } else {
                saved.add(r);
            }
        }
        ObjectNode out = Json.obj();
        out.set("saved", saved);
        out.set("failed", failed);
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 试跑 / 统计 / 重建索引

    /** 试跑口径 SQL（经 Harness 校验的只读查询，最多 50 行） */
    @PostMapping("/{id}/verify")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<JsonNode> verify(@PathVariable Long id) {
        String spaceId = UserContext.spaceId();
        MetricDef m = metricService.get(spaceId, id);
        BizException.check(notBlank(m.getCaliberSql()), "该指标还没有口径 SQL");
        metricService.markUsed(m.getId());  // 试跑算一次使用（低频清理重新计时）
        ToolPlugin p = null;
        if (m.getPluginId() != null) {
            try {
                p = mcpService.get(spaceId, m.getPluginId());
            } catch (BizException ignored) {
                // 指标绑定的数据源已被删除，退回默认数据源
            }
        }
        if (p == null) p = mcpService.defaultServer(spaceId);
        BizException.check(p != null, "没有可用的数据源，请先在「MCP 数据源」中配置");
        ObjectNode req = Json.obj();
        req.set("server", mcpService.executorSpec(p));
        req.put("sql", m.getCaliberSql());
        req.put("max_rows", 50);
        req.set("harness", harnessService.payload(spaceId, UserContext.userId(), UserContext.roleCode(), UserContext.perms()));
        req.set("user", userNode(spaceId));
        return R.ok(executor.post("/datasource/query", req, 180));
    }

    @GetMapping("/domains")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<List<String>> domains() {
        return R.ok(metricService.domains(UserContext.spaceId()));
    }

    /** 选依赖用的轻量列表：某一类型的全部指标（不分页，按名称排序，最多 2000 个） */
    @GetMapping("/options")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<ArrayNode> options(@RequestParam(required = false) String type) {
        LambdaQueryWrapper<MetricDef> w = new LambdaQueryWrapper<MetricDef>()
                .select(MetricDef::getId, MetricDef::getCode, MetricDef::getName, MetricDef::getMetricType, MetricDef::getDomain, MetricDef::getStatus)
                .eq(MetricDef::getSpaceId, UserContext.spaceId());
        if (notBlank(type)) w.eq(MetricDef::getMetricType, type);
        w.orderByAsc(MetricDef::getName).last("limit 2000");
        ArrayNode out = Json.arr();
        for (MetricDef m : metricMapper.selectList(w)) {
            out.add(Json.obj().put("id", m.getId()).put("code", m.getCode()).put("name", m.getName())
                    .put("metricType", m.getMetricType()).put("domain", m.getDomain()).put("status", m.getStatus()));
        }
        return R.ok(out);
    }

    /** {total, byType:{atomic..}, bySource:{..}, byStatus:{..}, byDomain:{..}, indexFailed} */
    @GetMapping("/stats")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<Map<String, Object>> stats() {
        List<MetricDef> all = metricMapper.selectList(new LambdaQueryWrapper<MetricDef>()
                .select(MetricDef::getId, MetricDef::getMetricType, MetricDef::getSource, MetricDef::getStatus,
                        MetricDef::getDomain, MetricDef::getIndexStatus)
                .eq(MetricDef::getSpaceId, UserContext.spaceId()));
        Map<String, Long> byType = new LinkedHashMap<>();
        for (String k : List.of("atomic", "derived", "composite")) byType.put(k, 0L);
        Map<String, Long> bySource = new LinkedHashMap<>();
        for (String k : List.of("manual", "sql_import", "ai_generated", "ai_auto")) bySource.put(k, 0L);
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (String k : List.of("active", "draft", "disabled")) byStatus.put(k, 0L);
        Map<String, Long> byDomain = new LinkedHashMap<>();
        long indexFailed = 0;
        for (MetricDef m : all) {
            if (m == null) continue;
            byType.merge(orDefault(m.getMetricType(), "atomic"), 1L, Long::sum);
            bySource.merge(orDefault(m.getSource(), "manual"), 1L, Long::sum);
            byStatus.merge(orDefault(m.getStatus(), "active"), 1L, Long::sum);
            byDomain.merge(notBlank(m.getDomain()) ? m.getDomain() : "未分域", 1L, Long::sum);
            if ("failed".equals(m.getIndexStatus())) indexFailed++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", all.size());
        out.put("byType", byType);
        out.put("bySource", bySource);
        out.put("byStatus", byStatus);
        out.put("byDomain", byDomain);
        out.put("indexFailed", indexFailed);
        return R.ok(out);
    }

    /** 本空间全部指标重建向量索引 */
    @PostMapping("/reindex")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<Map<String, Object>> reindex() {
        List<MetricDef> all = metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, UserContext.spaceId()));
        int indexed = 0, failed = 0;
        for (MetricDef m : all) {
            indexService.indexMetric(m);
            if ("failed".equals(m.getIndexStatus())) failed++;
            else indexed++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", all.size());
        out.put("indexed", indexed);
        out.put("failed", failed);
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 辅助

    /** 请求体里显式给了数据源时校验它属于当前空间 */
    private void checkPlugin(String spaceId, JsonNode body) {
        JsonNode pid = first(body, "pluginId", "plugin_id");
        if (pid != null && pid.asLong(0) > 0) mcpService.get(spaceId, pid.asLong());
    }

    /** 只读取允许编辑的字段（兼容驼峰与下划线；数组字段也接受逗号分隔的字符串） */
    private MetricDef fromBody(JsonNode b) {
        BizException.check(b != null && b.isObject(), "请求体格式错误");
        MetricDef m = new MetricDef();
        m.setName(str(b, "name"));
        m.setCode(str(b, "code"));
        m.setMetricType(str(b, "metricType", "metric_type"));
        m.setUnit(str(b, "unit"));
        m.setPeriod(str(b, "period"));
        m.setDomain(str(b, "domain"));
        m.setSecurityLevel(str(b, "securityLevel", "security_level"));
        m.setDimensions(list(b, "dimensions"));
        m.setSourceTables(list(b, "sourceTables", "source_tables"));
        JsonNode deps = first(b, "dependsOn", "depends_on");
        if (deps != null && deps.isArray()) m.setDependsOn(deps);
        m.setCaliber(str(b, "caliber"));
        m.setCaliberSql(str(b, "caliberSql", "caliber_sql"));
        JsonNode pid = first(b, "pluginId", "plugin_id");
        if (pid != null && pid.asLong(0) > 0) m.setPluginId(pid.asLong());
        m.setTimeColumn(str(b, "timeColumn", "time_column"));
        m.setSynonyms(list(b, "synonyms"));
        String status = str(b, "status");
        if (status != null && STATUSES.contains(status)) m.setStatus(status);
        return m;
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

    private static JsonNode first(JsonNode b, String... fields) {
        if (b == null) return null;
        for (String f : fields) {
            JsonNode v = b.get(f);
            if (v != null && !v.isNull()) return v;
        }
        return null;
    }

    private static String str(JsonNode b, String... fields) {
        JsonNode v = first(b, fields);
        if (v == null) return null;
        String s = v.asText("").trim();
        return s.isEmpty() ? null : s;
    }

    private static ArrayNode list(JsonNode b, String... fields) {
        ArrayNode a = Json.arr();
        JsonNode v = first(b, fields);
        if (v == null) return a;
        if (v.isArray()) {
            for (JsonNode x : v) {
                String s = x.asText("").trim();
                if (!s.isEmpty()) a.add(s);
            }
        } else {
            for (String s : v.asText("").split("[,，、\\n]")) {
                if (!s.isBlank()) a.add(s.trim());
            }
        }
        return a;
    }

    private static String orDefault(String s, String def) {
        return s == null || s.isBlank() ? def : s;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
