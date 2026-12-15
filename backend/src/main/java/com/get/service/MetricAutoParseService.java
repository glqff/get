package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.Agent;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.MetricOpsEntities.MetricAutoConfig;
import com.get.entity.MetricOpsEntities.MetricCandidate;
import com.get.entity.MetricOpsEntities.MetricParseRun;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.entity.Space;
import com.get.mapper.CoreMappers.SpaceMapper;
import com.get.mapper.Mappers.MetricDefMapper;
import com.get.mapper.MetricOpsMappers.MetricAutoConfigMapper;
import com.get.mapper.MetricOpsMappers.MetricCandidateMapper;
import com.get.mapper.MetricOpsMappers.MetricParseRunMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 指标按提问频次自动解析（T+1）。
 * <p>
 * 问数时指标库里没有的指标，主 Agent 会临时给出口径（回合结果 result.metrics 里 is_new=true）。开启本功能后这些指标不再
 * 当场登记，而是每天到了配置的时间（默认 10:00）读取前一天（T）的问数记录（chat_turn，即模型结果表）：
 * <ol>
 *   <li>按「口径指纹」（规整后的口径 SQL）归并同一个口径，统计提问人数（UV）、提问次数、同一个人最多问了几次；</li>
 *   <li>达到条件——多人：UV &gt; uvGt 且次数 &gt; countGt；或单人：同一人次数 &gt; singleGt——才解析；</li>
 *   <li>指标库里已有同口径（指纹相同，或模型判断写法不同但口径相同）的不再解析，只把用户的叫法补进同义词；</li>
 *   <li>新口径交给模型，与名字相近 / 同表同聚合的已有指标区分命名（如「GMV」与「风控GMV」），登记为 source=ai_auto。</li>
 * </ol>
 * 统计与模型调用在执行器（/metrics/auto-parse），这里负责取数、落库、记录批次与候选。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MetricAutoParseService {
    /** 计入统计的会话来源：网页、对外 MCP、各消息通道；评测、RSI 自动跑出来的回合不算 */
    private static final Set<String> USER_SOURCES = Set.of("web", "mcp", "feishu", "wecom", "dingtalk", "webhook");
    private static final Set<String> PUBLISH = Set.of("active", "draft");
    /** 新建指标的登记顺序：被依赖的先登记（原子 → 派生 → 复合），后面的才能把依赖填进去 */
    private static final Map<String, Integer> TYPE_ORDER = Map.of("atomic", 0, "derived", 1, "composite", 2);

    private final MetricAutoConfigMapper configMapper;
    private final MetricParseRunMapper runMapper;
    private final MetricCandidateMapper candidateMapper;
    private final MetricDefMapper metricMapper;
    private final SpaceMapper spaceMapper;
    private final MetricService metricService;
    private final IndexService indexService;
    private final AgentService agentService;
    private final ModelService modelService;
    private final McpService mcpService;
    private final UsageRecorder usageRecorder;
    private final ExecutorClient executor;
    private final JdbcTemplate jdbc;
    /** 一次只跑一个解析批次：每个批次可能要调好几次模型 */
    private final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "metric-auto-parse");
        t.setDaemon(true);
        return t;
    });
    private final Set<String> running = ConcurrentHashMap.newKeySet();

    // ------------------------------------------------------------------ 配置

    public static MetricAutoConfig defaults(String spaceId) {
        MetricAutoConfig c = new MetricAutoConfig();
        c.setSpaceId(spaceId);
        c.setEnabled(true);
        c.setRunTime("10:00");
        c.setWindowDays(1);
        c.setUvGt(2);
        c.setCountGt(2);
        c.setSingleGt(3);
        c.setPublishStatus("active");
        return c;
    }

    public MetricAutoConfig config(String spaceId) {
        MetricAutoConfig c = configMapper.selectById(spaceId);
        return c == null ? defaults(spaceId) : c;
    }

    public MetricAutoConfig saveConfig(String spaceId, JsonNode b, Long userId) {
        BizException.check(b != null && b.isObject(), "请求体格式错误");
        MetricAutoConfig cur = configMapper.selectById(spaceId);
        MetricAutoConfig c = cur == null ? defaults(spaceId) : cur;
        if (b.has("enabled")) c.setEnabled(b.get("enabled").asBoolean(true));
        if (b.hasNonNull("runTime")) {
            String t = b.get("runTime").asText("").trim();
            BizException.check(t.matches("^([01]\\d|2[0-3]):[0-5]\\d$"), "解析时间格式应为 HH:mm，例如 10:00");
            c.setRunTime(t);
        }
        if (b.hasNonNull("windowDays")) c.setWindowDays(range(b.get("windowDays").asInt(1), 1, 30, "统计天数"));
        if (b.hasNonNull("uvGt")) c.setUvGt(range(b.get("uvGt").asInt(2), 0, 10000, "提问人数阈值"));
        if (b.hasNonNull("countGt")) c.setCountGt(range(b.get("countGt").asInt(2), 0, 100000, "提问次数阈值"));
        if (b.hasNonNull("singleGt")) c.setSingleGt(range(b.get("singleGt").asInt(3), 0, 100000, "单人提问次数阈值"));
        if (b.hasNonNull("publishStatus")) {
            String s = b.get("publishStatus").asText("");
            BizException.check(PUBLISH.contains(s), "解析出的指标只能直接生效（active）或放草稿（draft）");
            c.setPublishStatus(s);
        }
        c.setUpdatedBy(userId);
        if (cur == null) configMapper.insert(c);
        else configMapper.updateById(c);
        return c;
    }

    private static int range(int v, int lo, int hi, String what) {
        BizException.check(v >= lo && v <= hi, what + "应在 " + lo + "～" + hi + " 之间");
        return v;
    }

    // ------------------------------------------------------------------ 定时：每天到点解析前一天（T）

    @Scheduled(initialDelay = 90_000, fixedDelay = 60_000)
    public void tick() {
        try {
            LocalDateTime now = LocalDateTime.now();
            LocalDate t = now.toLocalDate().minusDays(1);
            for (Space s : spaceMapper.selectList(new LambdaQueryWrapper<Space>().select(Space::getId))) {
                MetricAutoConfig c = config(s.getId());
                if (!Boolean.TRUE.equals(c.getEnabled())) continue;
                if (c.getLastBizDate() != null && !c.getLastBizDate().isBefore(t)) continue;
                if (now.toLocalTime().isBefore(LocalTime.parse(c.getRunTime()))) continue;
                // 先记下已覆盖到 T：失败了也不会每分钟重试（界面上可以手动重新解析）
                c.setLastBizDate(t);
                if (configMapper.selectById(s.getId()) == null) configMapper.insert(c);
                else configMapper.updateById(c);
                try {
                    start(s.getId(), t, "schedule", null);
                } catch (Exception e) {
                    log.warn("metric auto parse for space {} not started: {}", s.getId(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("metric auto parse tick failed: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 执行

    /** 异步解析某一天（T）的问数记录，返回批次 id */
    public Long start(String spaceId, LocalDate bizDate, String trigger, Long operatorId) {
        BizException.check(bizDate != null && !bizDate.isAfter(LocalDate.now()), "只能解析今天及以前的问数记录");
        BizException.check(running.add(spaceId), "这个空间正在解析，请等这一批结束");
        MetricParseRun run = new MetricParseRun();
        run.setSpaceId(spaceId);
        run.setBizDate(bizDate);
        run.setTriggerType(trigger);
        run.setStatus("running");
        run.setInputTokens(0L);
        run.setOutputTokens(0L);
        run.setOperatorId(operatorId);
        run.setStartedAt(LocalDateTime.now());
        try {
            runMapper.insert(run);
            pool.submit(() -> {
                try {
                    execute(run);
                } catch (Exception e) {
                    log.warn("metric auto parse run {} failed", run.getId(), e);
                    run.setStatus("failed");
                    run.setError(trim(e.getMessage() == null ? e.toString() : e.getMessage(), 2000));
                    run.setFinishedAt(LocalDateTime.now());
                    runMapper.updateById(run);
                } finally {
                    running.remove(spaceId);
                }
            });
        } catch (RuntimeException e) {
            running.remove(spaceId);
            throw e;
        }
        return run.getId();
    }

    public boolean isRunning(String spaceId) {
        return running.contains(spaceId);
    }

    void execute(MetricParseRun run) {
        String spaceId = run.getSpaceId();
        MetricAutoConfig cfg = config(spaceId);
        LocalDate from = run.getBizDate().minusDays(Math.max(1, cfg.getWindowDays()) - 1L);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT t.id, t.user_id, t.asker, t.session_id, t.question, t.created_at, JSON_EXTRACT(t.result, '$.metrics') AS metrics, s.source "
                        + "FROM chat_turn t JOIN chat_session s ON s.id = t.session_id "
                        + "WHERE t.space_id = ? AND t.created_at >= ? AND t.created_at < ? AND t.status = 'success' "
                        + "AND t.intent IN ('metric', 'analysis') ORDER BY t.id LIMIT 20000",
                spaceId, from.atStartOfDay(), run.getBizDate().plusDays(1).atStartOfDay());

        List<MetricDef> existing = metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId));
        Set<String> codes = new HashSet<>();
        existing.forEach(m -> codes.add(m.getCode()));

        ArrayNode occ = Json.arr();
        int turns = 0;
        for (Map<String, Object> r : rows) {
            if (!USER_SOURCES.contains(String.valueOf(r.get("source")))) continue;
            turns++;
            JsonNode metrics = r.get("metrics") == null ? null : Json.readQuiet(String.valueOf(r.get("metrics")));
            if (metrics == null || !metrics.isArray()) continue;
            for (JsonNode m : metrics) {
                String code = m.path("code").asText("");
                // 已经在指标库里的（问数时命中的，或者以前当场登记过的）不用再解析
                if (!code.isBlank() && codes.contains(code)) continue;
                if (!m.path("is_new").asBoolean(code.isBlank())) continue;
                ObjectNode o = Json.obj();
                o.put("turn_id", ((Number) r.get("id")).longValue());
                Object asker = r.get("asker");
                Object uid = r.get("user_id");
                o.put("asker", asker != null ? asker.toString() : uid != null ? "u:" + uid : "s:" + r.get("session_id"));
                o.put("question", trim(String.valueOf(r.get("question")), 300));
                o.put("created_at", String.valueOf(r.get("created_at")));
                o.set("metric", m);
                occ.add(o);
            }
        }

        ObjectNode stats = Json.obj().put("turns", turns).put("occurrences", occ.size());
        if (occ.isEmpty()) {
            for (String k : List.of("candidates", "qualified", "created", "sameExists", "distinguished", "failed")) stats.put(k, 0);
            finish(run, stats, null, "success");
            return;
        }

        Agent main = agentService.main(spaceId);
        JsonNode spec = modelService.specs(spaceId, main.getModelRef()).get(0);
        ToolPlugin ds = mcpService.defaultServer(spaceId);
        ObjectNode req = Json.obj();
        req.set("model", spec);
        req.put("ds_type", McpService.sqlDialect(ds));
        req.set("thresholds", Json.obj().put("uv_gt", cfg.getUvGt()).put("count_gt", cfg.getCountGt()).put("single_gt", cfg.getSingleGt()));
        req.set("occurrences", occ);
        ArrayNode ex = Json.arr();
        for (MetricDef m : existing) {
            ex.add(Json.obj().put("id", m.getId()).put("code", m.getCode()).put("name", m.getName())
                    .put("metric_type", m.getMetricType() == null ? "atomic" : m.getMetricType())
                    .put("domain", m.getDomain() == null ? "" : m.getDomain()).put("caliber", m.getCaliber() == null ? "" : m.getCaliber())
                    .put("caliber_sql", m.getCaliberSql() == null ? "" : m.getCaliberSql())
                    .set("synonyms", m.getSynonyms() == null ? Json.arr() : m.getSynonyms()));
        }
        req.set("existing", ex);
        req.set("domains", Json.arr(metricService.domains(spaceId)));

        long t0 = System.currentTimeMillis();
        JsonNode resp;
        try {
            resp = executor.post("/metrics/auto-parse", req, 1500);
        } catch (Exception e) {
            usageRecorder.record(spaceId, main.getId(), null, null, run.getOperatorId(), triggerOf(run), "metric_auto_parse",
                    spec.path("ref").asText(null), Json.obj(), System.currentTimeMillis() - t0, "failed", trim(e.getMessage(), 500), null);
            throw e;
        }
        JsonNode usage = resp.path("usage");
        run.setInputTokens(usage.path("input_tokens").asLong(0));
        run.setOutputTokens(usage.path("output_tokens").asLong(0));
        usageRecorder.record(spaceId, main.getId(), null, null, run.getOperatorId(), triggerOf(run), "metric_auto_parse",
                spec.path("ref").asText(null), usage, System.currentTimeMillis() - t0, "success", null, null);

        Long defaultPlugin = ds == null ? null : ds.getId();
        List<JsonNode> cands = new ArrayList<>();
        resp.path("candidates").forEach(cands::add);
        // 先把要新建的按 原子 → 派生 → 复合 登记：被依赖的先有 id，依赖它的才能填上（指标血缘）
        List<Integer> toCreate = new ArrayList<>();
        for (int i = 0; i < cands.size(); i++) {
            if ("created".equals(cands.get(i).path("decision").asText())) toCreate.add(i);
        }
        toCreate.sort(Comparator.comparingInt(i -> TYPE_ORDER.getOrDefault(cands.get(i).path("metric").path("metric_type").asText("atomic"), 0)));
        Map<Integer, Object> outcome = new HashMap<>();  // 候选下标 → 登记好的指标，或登记失败的原因
        Map<String, Long> byFp = new HashMap<>();        // 本批新登记指标的口径指纹 → id
        for (int i : toCreate) {
            JsonNode c = cands.get(i);
            try {
                MetricDef saved = register(spaceId, c.path("metric"), cfg.getPublishStatus(), defaultPlugin, byFp);
                String fp = c.path("fingerprint").asText("");
                if (!fp.isBlank()) byFp.put(fp, saved.getId());
                outcome.put(i, saved);
            } catch (Exception e) {
                outcome.put(i, e.getMessage() == null ? e.toString() : e.getMessage());
            }
        }
        int created = 0, failed = 0;
        for (int ci = 0; ci < cands.size(); ci++) {
            JsonNode c = cands.get(ci);
            MetricCandidate mc = new MetricCandidate();
            mc.setSpaceId(spaceId);
            mc.setRunId(run.getId());
            mc.setBizDate(run.getBizDate());
            mc.setFingerprint(c.path("fingerprint").asText(""));
            mc.setName(trim(c.path("name").asText("未命名"), 128));
            mc.setNameVariants(c.path("name_variants").isArray() ? c.get("name_variants") : Json.arr());
            mc.setUv(c.path("uv").asInt());
            mc.setAskCount(c.path("ask_count").asInt());
            mc.setMaxUserCount(c.path("max_user_count").asInt());
            mc.setQualified(c.path("qualified").asBoolean());
            mc.setDecision(c.path("decision").asText("below"));
            mc.setSimilar(c.path("similar").isArray() ? c.get("similar") : Json.arr());
            mc.setDefinition(c.path("definition").isObject() ? c.get("definition") : Json.obj());
            mc.setSamples(c.path("samples").isArray() ? c.get("samples") : Json.arr());
            mc.setDomain(trim(c.path("definition").path("domain").asText(null), 64));
            String reason = c.path("reason").asText("");
            switch (mc.getDecision()) {
                case "created" -> {
                    if (outcome.get(ci) instanceof MetricDef saved) {
                        mc.setMetricId(saved.getId());
                        mc.setFinalName(saved.getName());
                        mc.setDomain(saved.getDomain());
                        created++;
                    } else {
                        mc.setDecision("failed");
                        reason += "；登记失败：" + outcome.get(ci);
                        failed++;
                    }
                }
                case "same_exists" -> {
                    MetricDef hit = metricService.byCode(spaceId, c.path("matched_code").asText(null));
                    if (hit != null) {
                        metricService.markUsed(hit.getId());  // 有人问到了同口径：算这个指标被用过
                        hit.setLastUsedAt(LocalDateTime.now());  // 下面补同义词会整行写回，别把刚记的时间盖掉
                        hit.setCleanupAt(null);  // 同理：待清理标记已由事件取消，置空后整行写回时不会再写回旧日期
                        mc.setMetricId(hit.getId());
                        mc.setFinalName(hit.getName());
                        if (mc.getDomain() == null) mc.setDomain(hit.getDomain());
                        List<String> add = Json.strings(c.path("add_synonyms"));
                        if (!add.isEmpty() && addSynonyms(hit, add)) reason += "；已把「" + String.join("、", add) + "」加进它的同义词";
                    }
                }
                case "failed" -> failed++;
                default -> { }
            }
            mc.setReason(trim(reason, 1000));
            mc.setCreatedAt(LocalDateTime.now());
            candidateMapper.insert(mc);
        }
        stats.setAll((ObjectNode) (resp.path("stats").isObject() ? resp.get("stats") : Json.obj()));
        stats.put("turns", turns).put("created", created).put("failed", failed);
        String err = resp.path("errors").isArray() && resp.get("errors").size() > 0 ? String.join("；", Json.strings(resp.get("errors"))) : null;
        finish(run, stats, err, "success");
    }

    /**
     * 登记一个新口径指标。依赖（depends_on）里 {"code"} 指已有指标，{"fp"} 指本批先登记好的指标（byFp 里按口径指纹找）；
     * 类型对不上的（派生只基于原子、复合只依赖派生）由 save 按宽松规则丢掉。
     */
    private MetricDef register(String spaceId, JsonNode m, String status, Long defaultPlugin, Map<String, Long> byFp) {
        MetricDef d = new MetricDef();
        d.setName(trim(m.path("name").asText(""), 120));
        String code = m.path("code").asText("");
        d.setCode(code.matches("^[A-Za-z][A-Za-z0-9_]{1,62}$") && metricService.byCode(spaceId, code) == null ? code : null);
        d.setMetricType(m.path("metric_type").asText("atomic"));
        d.setUnit(blankToNull(m.path("unit").asText("")));
        d.setPeriod(m.path("period").asText("day"));
        d.setDomain(blankToNull(m.path("domain").asText("")));
        d.setSecurityLevel("L1");
        d.setDimensions(m.path("dimensions").isArray() ? m.get("dimensions") : Json.arr());
        d.setSourceTables(m.path("source_tables").isArray() ? m.get("source_tables") : Json.arr());
        d.setCaliber(blankToNull(m.path("caliber").asText("")));
        d.setCaliberSql(blankToNull(m.path("caliber_sql").asText("")));
        d.setTimeColumn(blankToNull(m.path("time_column").asText("")));
        d.setSynonyms(m.path("synonyms").isArray() ? m.get("synonyms") : Json.arr());
        Long plugin = m.path("plugin_id").isNumber() ? m.get("plugin_id").asLong() : defaultPlugin;
        if (plugin != null) {
            try {
                mcpService.get(spaceId, plugin);
                d.setPluginId(plugin);
            } catch (BizException ignored) {
                d.setPluginId(defaultPlugin);
            }
        }
        ArrayNode deps = Json.arr();
        Set<Long> seen = new HashSet<>();
        for (JsonNode r : m.path("depends_on")) {
            Long id = null;
            if (r.hasNonNull("code")) {
                MetricDef hit = metricService.byCode(spaceId, r.get("code").asText());
                if (hit != null) id = hit.getId();
            } else if (r.hasNonNull("fp")) {
                id = byFp.get(r.get("fp").asText());
            }
            if (id != null && seen.add(id)) deps.add(id);
        }
        if (!deps.isEmpty()) d.setDependsOn(deps);
        d.setStatus(status);
        d.setSource("ai_auto");
        return metricService.save(spaceId, d, null);
    }

    /** 把用户的其他叫法补进已有指标的同义词（问数检索时也能命中）；有新增时返回 true */
    private boolean addSynonyms(MetricDef m, List<String> names) {
        // 白名单里的指标不参与指标治理：自动解析不改它
        if (Boolean.TRUE.equals(m.getKeepForever())) return false;
        Set<String> syn = new LinkedHashSet<>(Json.strings(m.getSynonyms()));
        boolean changed = false;
        for (String n : names) {
            if (n == null || n.isBlank() || n.equals(m.getName()) || syn.size() >= 20) continue;
            changed |= syn.add(n.trim());
        }
        if (!changed) return false;
        m.setSynonyms(Json.arr(syn));
        metricMapper.updateById(m);
        indexService.indexMetric(m);
        return true;
    }

    private void finish(MetricParseRun run, ObjectNode stats, String error, String status) {
        run.setStats(stats);
        run.setError(trim(error, 2000));
        run.setStatus(status);
        run.setFinishedAt(LocalDateTime.now());
        runMapper.updateById(run);
    }

    // ------------------------------------------------------------------ 查询

    public List<MetricParseRun> runs(String spaceId, int limit) {
        return runMapper.selectList(new LambdaQueryWrapper<MetricParseRun>().eq(MetricParseRun::getSpaceId, spaceId)
                .orderByDesc(MetricParseRun::getId).last("limit " + Math.max(1, Math.min(limit, 100))));
    }

    public MetricParseRun run(String spaceId, Long id) {
        MetricParseRun r = id == null ? null : runMapper.selectById(id);
        if (r == null || !r.getSpaceId().equals(spaceId)) throw BizException.notFound("解析批次");
        return r;
    }

    public List<MetricCandidate> candidates(Long runId) {
        return candidateMapper.selectList(new LambdaQueryWrapper<MetricCandidate>().eq(MetricCandidate::getRunId, runId)
                .orderByDesc(MetricCandidate::getQualified).orderByDesc(MetricCandidate::getUv).orderByDesc(MetricCandidate::getAskCount));
    }

    /** 某一天（T）最近一个成功批次的候选（治理推送用）；没有批次时返回空 */
    public List<MetricCandidate> latestCandidates(String spaceId, LocalDate bizDate) {
        MetricParseRun r = runMapper.selectOne(new LambdaQueryWrapper<MetricParseRun>().eq(MetricParseRun::getSpaceId, spaceId)
                .eq(MetricParseRun::getBizDate, bizDate).eq(MetricParseRun::getStatus, "success")
                .orderByDesc(MetricParseRun::getId).last("limit 1"));
        return r == null ? List.of() : candidates(r.getId());
    }

    private static String triggerOf(MetricParseRun run) {
        return "schedule".equals(run.getTriggerType()) ? "schedule" : "api";
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    static String trim(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
