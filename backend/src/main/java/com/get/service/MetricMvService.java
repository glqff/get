package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.MetricOpsEntities.MetricMv;
import com.get.entity.MetricOpsEntities.MetricMvConfig;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.MetricDefMapper;
import com.get.mapper.Mappers.ToolPluginMapper;
import com.get.mapper.MetricOpsMappers.MetricMvConfigMapper;
import com.get.mapper.MetricOpsMappers.MetricMvMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 指标物化加速：读 OLAP 表（Doris / StarRocks）的指标自动建异步物化视图，查询由引擎透明改写到视图上，
 * 问数、试跑、定时任务都不用改 SQL。非 OLAP 数据源（MySQL / Hive / JDBC / 自定义 MCP）不提供。
 * <ul>
 *   <li>指标新建 / 修改后（MetricChangedEvent）按口径指纹判断要不要建、重建；指标删除、停用或换成非 OLAP 数据源时删掉视图；</li>
 *   <li>每分钟查一次正在建的视图的进度；每 10 分钟对账一次（兜底：事件丢失、数据源被删、视图被手动删掉）；</li>
 *   <li>视图第一次建好后自动验证一次：EXPLAIN 看是否命中改写，开 / 关改写对比耗时，并核对结果一致。</li>
 * </ul>
 * 建删语句由执行器经数据源内置 SQL 服务的 manage_mv 工具执行，这个工具只认 get_mv_ 开头的视图名（见 executor/app/metric_mv.py）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MetricMvService {
    public static final Set<String> OLAP = Set.of("doris", "starrocks", "clickhouse");
    /** 可能存在视图的状态 */
    private static final Set<String> LIVE = Set.of("building", "ready", "stale", "failed");
    private static final Map<String, String> DS_LABEL = Map.of("doris", "Doris", "starrocks", "StarRocks", "clickhouse", "ClickHouse",
            "mysql", "MySQL", "hive", "Hive", "custom", "自定义 MCP", "jdbc", "JDBC 数据源");

    private final MetricMvMapper mvMapper;
    private final MetricMvConfigMapper configMapper;
    private final MetricDefMapper metricMapper;
    private final ToolPluginMapper pluginMapper;
    private final McpService mcpService;
    private final ExecutorClient executor;

    /** 建删视图、查状态都放进这一条线程里排队：同一时间只跑一条 DDL，不和问数抢数据源 */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "metric-mv");
        t.setDaemon(true);
        return t;
    });
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private final Map<Long, Object> locks = new ConcurrentHashMap<>();
    private volatile long lastFullCheck = 0;

    /** 不能建的原因：code = na（非 OLAP）/ nosource / inactive / unsupported */
    public record Gate(String code, String message) {}

    // ================================================================== 设置

    public MetricMvConfig config(String spaceId) {
        MetricMvConfig c = configMapper.selectById(spaceId);
        if (c == null) {
            c = new MetricMvConfig();
            c.setSpaceId(spaceId);
        }
        if (c.getAutoCreate() == null) c.setAutoCreate(true);
        if (!validRefresh(c.getRefresh())) c.setRefresh("hourly");
        if (c.getMaxDims() == null) c.setMaxDims(4);
        if (c.getNdvLimit() == null) c.setNdvLimit(200);
        if (c.getSkipLowGain() == null) c.setSkipLowGain(false);
        return c;
    }

    public MetricMvConfig saveConfig(String spaceId, JsonNode b, Long userId) {
        boolean exists = configMapper.selectById(spaceId) != null;
        MetricMvConfig c = config(spaceId);
        if (b.has("autoCreate")) c.setAutoCreate(b.path("autoCreate").asBoolean(true));
        if (b.has("refresh")) {
            String r = b.path("refresh").asText("hourly");
            BizException.check(validRefresh(r), "刷新方式只支持每小时、每天定时（HH:mm）或手动");
            c.setRefresh(r);
        }
        if (b.has("maxDims")) c.setMaxDims(Math.max(0, Math.min(8, b.path("maxDims").asInt(4))));
        if (b.has("ndvLimit")) c.setNdvLimit(Math.max(1, Math.min(100000, b.path("ndvLimit").asInt(200))));
        if (b.has("skipLowGain")) c.setSkipLowGain(b.path("skipLowGain").asBoolean(false));
        c.setUpdatedBy(userId);
        if (exists) configMapper.updateById(c);
        else configMapper.insert(c);
        boolean turnedOn = Boolean.TRUE.equals(c.getAutoCreate());
        if (turnedOn) enqueueSpace(spaceId);
        return c;
    }

    public static boolean validRefresh(String r) {
        return "hourly".equals(r) || "manual".equals(r) || (r != null && r.matches("daily@([01]\\d|2[0-3]):[0-5]\\d"));
    }

    // ================================================================== 查询

    public MetricMv byMetric(Long metricId) {
        return mvMapper.selectOne(new LambdaQueryWrapper<MetricMv>().eq(MetricMv::getMetricId, metricId).last("limit 1"));
    }

    /** 指标列表用：每个指标一条摘要（数据源、是不是 OLAP、加速状态、最近一次验证） */
    public List<ObjectNode> summaries(String spaceId) {
        List<MetricDef> metrics = metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId)
                .select(MetricDef::getId, MetricDef::getSpaceId, MetricDef::getPluginId, MetricDef::getStatus, MetricDef::getCaliberSql));
        Map<Long, ToolPlugin> plugins = new HashMap<>();
        for (ToolPlugin p : mcpService.list(spaceId)) plugins.put(p.getId(), p);
        ToolPlugin def = mcpService.defaultServer(spaceId);
        Map<Long, MetricMv> rows = new HashMap<>();
        for (MetricMv r : mvMapper.selectList(new LambdaQueryWrapper<MetricMv>().eq(MetricMv::getSpaceId, spaceId))) rows.put(r.getMetricId(), r);
        boolean auto = Boolean.TRUE.equals(config(spaceId).getAutoCreate());
        List<ObjectNode> out = new ArrayList<>();
        for (MetricDef m : metrics) {
            ToolPlugin p = m.getPluginId() != null ? plugins.get(m.getPluginId()) : def;
            ObjectNode o = Json.obj();
            o.put("metricId", m.getId());
            o.put("defaultSource", m.getPluginId() == null);
            if (p != null) {
                o.put("pluginId", p.getId());
                o.put("pluginName", p.getName());
                o.put("engine", lower(p.getDsType()));
                o.put("olap", OLAP.contains(lower(p.getDsType())));
            } else {
                o.put("olap", false);
            }
            MetricMv r = rows.get(m.getId());
            Gate g = gate(m, p);
            if (r != null && (g == null || "off".equals(r.getStatus()))) {
                brief(o, r);
            } else {
                o.put("status", g == null ? "none" : g.code());
                o.put("message", g == null ? (auto ? "排队中，稍后自动建" : "还没建物化视图") : g.message());
            }
            out.add(o);
        }
        return out;
    }

    private void brief(ObjectNode o, MetricMv r) {
        o.put("status", r.getStatus());
        o.put("message", r.getMessage());
        o.put("mvName", r.getMvName());
        o.put("mvDatabase", r.getMvDatabase());
        if (r.getRowsCount() != null) o.put("rowsCount", r.getRowsCount());
        if (r.getBaseRows() != null) o.put("baseRows", r.getBaseRows());
        if (r.getLastRefreshAt() != null) o.put("lastRefreshAt", r.getLastRefreshAt().toString());
        JsonNode v = r.getVerify();
        if (v != null && v.isObject()) {
            o.put("hit", v.path("hit").asBoolean(false));
            o.put("allHit", v.path("all_hit").asBoolean(false));
            if (v.has("mv_ms")) o.put("mvMs", v.path("mv_ms").asLong());
            if (v.has("base_ms")) o.put("baseMs", v.path("base_ms").asLong());
            if (v.hasNonNull("same")) o.put("same", v.path("same").asBoolean());
        }
    }

    /** 某个指标的加速详情；没有记录时返回一条未保存的记录，status 说明能不能建。live=true 时顺带查一次视图的实时状态 */
    public ObjectNode detail(String spaceId, Long metricId, boolean live) {
        MetricDef m = metric(spaceId, metricId);
        ToolPlugin p = effectivePlugin(m);
        Gate g = gate(m, p);
        MetricMv row = byMetric(metricId);
        if (row != null && live) row = checkStatus(row);
        ObjectNode o = Json.obj();
        o.put("metricId", metricId);
        o.put("metricName", m.getName());
        o.put("defaultSource", m.getPluginId() == null);
        if (p != null) {
            o.put("pluginId", p.getId());
            o.put("pluginName", p.getName());
            o.put("engine", lower(p.getDsType()));
            o.put("olap", OLAP.contains(lower(p.getDsType())));
        } else {
            o.put("olap", false);
        }
        o.put("canBuild", g == null);
        if (g != null) {
            o.put("gate", g.code());
            o.put("gateMessage", g.message());
        }
        MetricMvConfig c = config(spaceId);
        o.put("defaultRefresh", c.getRefresh());
        if (row != null) {
            o.set("mv", Json.tree(row));
        } else {
            ObjectNode mv = o.putObject("mv");
            mv.put("status", g == null ? "none" : g.code());
            mv.put("message", g == null ? "还没建物化视图" : g.message());
            mv.put("refresh", c.getRefresh());
        }
        return o;
    }

    // ================================================================== 用户操作

    /** 预览方案（不建）：可以带 dims（手选维度）、refresh */
    public JsonNode preview(String spaceId, Long metricId, JsonNode b) {
        MetricDef m = metric(spaceId, metricId);
        ToolPlugin p = effectivePlugin(m);
        Gate g = gate(m, p);
        BizException.check(g == null, g == null ? "" : g.message());
        MetricMvConfig c = config(spaceId);
        ObjectNode body = request(m, p, c, b.path("refresh").asText(c.getRefresh()), b.has("dims") && b.get("dims").isArray() && b.get("dims").size() > 0 ? b.get("dims") : null);
        return executor.post("/metrics/mv/plan", body, 300);
    }

    /** 手动建 / 重建：dims 不传 = 沿用之前的选择；传空数组 = 改回自动挑选；refresh 可选 */
    public MetricMv rebuild(String spaceId, Long metricId, JsonNode b, Long userId) {
        MetricDef m = metric(spaceId, metricId);
        ToolPlugin p = effectivePlugin(m);
        Gate g = gate(m, p);
        BizException.check(g == null, g == null ? "" : g.message());
        JsonNode dims = b.has("dims") ? (b.get("dims").isArray() ? b.get("dims") : Json.arr()) : null;
        String refresh = null;
        if (b.hasNonNull("refresh")) {
            refresh = b.get("refresh").asText();
            BizException.check(validRefresh(refresh), "刷新方式只支持每小时、每天定时（HH:mm）或手动");
        }
        synchronized (lock(metricId)) {
            return build(m, p, byMetric(metricId), dims, refresh, userId, false);
        }
    }

    public MetricMv refresh(String spaceId, Long metricId, boolean complete) {
        metric(spaceId, metricId);
        MetricMv row = byMetric(metricId);
        BizException.check(row != null && row.getMvName() != null && LIVE.contains(row.getStatus()), "这个指标还没有物化视图");
        ToolPlugin p = plugin(row.getPluginId());
        BizException.check(p != null, "指标的数据源已被删除");
        ObjectNode body = Json.obj();
        body.set("server", mcpService.executorSpec(p));
        body.put("mv_database", row.getMvDatabase());
        body.put("mv_name", row.getMvName());
        body.put("complete", complete);
        JsonNode r = executor.post("/metrics/mv/refresh", body, 180);
        BizException.check(r.path("ok").asBoolean(false), "刷新失败：" + r.path("error").asText(""));
        synchronized (lock(metricId)) {
            row = byMetric(metricId);
            row.setStatus("building");
            row.setMessage(null);
            mvMapper.updateById(row);
        }
        return row;
    }

    public MetricMv verify(String spaceId, Long metricId) {
        MetricDef m = metric(spaceId, metricId);
        MetricMv row = byMetric(metricId);
        BizException.check(row != null && row.getMvName() != null && Set.of("ready", "stale").contains(row.getStatus()),
                "视图还没建好（或者刷新失败了），建好后再验证");
        return doVerify(m, row);
    }

    /** 关闭这个指标的加速：删掉视图，记一条 off，之后口径变化也不会自动重建 */
    public MetricMv turnOff(String spaceId, Long metricId, Long userId) {
        MetricDef m = metric(spaceId, metricId);
        synchronized (lock(metricId)) {
            MetricMv row = byMetric(metricId);
            if (row == null) {
                row = new MetricMv();
                row.setSpaceId(spaceId);
                row.setMetricId(metricId);
                row.setPluginId(m.getPluginId());
                row.setRefresh(config(spaceId).getRefresh());
                row.setStatus("off");
                row.setMessage("已手动关闭加速");
                row.setUpdatedBy(userId);
                mvMapper.insert(row);
                return row;
            }
            if (row.getMvName() != null && LIVE.contains(row.getStatus())) {
                BizException.check(dropView(row.getPluginId(), row.getMvDatabase(), row.getMvName()), "删除物化视图失败，稍后再试");
            }
            clearView(row);
            row.setStatus("off");
            row.setMessage("已手动关闭加速：口径变化时也不会自动重建");
            row.setUpdatedBy(userId);
            mvMapper.updateById(row);
            return row;
        }
    }

    /** 给空间里所有能加速、还没有视图的指标建（手动关闭的除外）；返回排进队列的个数 */
    public int buildAll(String spaceId, Long userId) {
        int n = 0;
        for (MetricDef m : metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId))) {
            if (gate(m, effectivePlugin(m)) != null) continue;
            MetricMv row = byMetric(m.getId());
            if (row != null && Set.of("building", "ready", "stale", "off", "pending").contains(row.getStatus())) continue;
            Long id = m.getId();
            enqueue("build:" + id, () -> {
                synchronized (lock(id)) {
                    MetricDef cur = metricMapper.selectById(id);
                    if (cur == null) return;
                    ToolPlugin p = effectivePlugin(cur);
                    if (gate(cur, p) == null) build(cur, p, byMetric(id), null, null, userId, false);
                }
            });
            n++;
        }
        return n;
    }

    // ================================================================== 自动：事件、定时、对账

    @EventListener
    public void onMetricChanged(MetricChangedEvent e) {
        enqueue("sync:" + e.metricId(), () -> sync(e.metricId()));
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void tick() {
        try {
            // 正在建 / 刷新的视图：每分钟查一次进度
            for (MetricMv r : mvMapper.selectList(new LambdaQueryWrapper<MetricMv>().eq(MetricMv::getStatus, "building")
                    .select(MetricMv::getId, MetricMv::getMetricId))) {
                Long id = r.getId();
                enqueue("status:" + r.getMetricId(), () -> checkStatusById(id));
            }
            if (System.currentTimeMillis() - lastFullCheck < 10 * 60_000L) return;
            lastFullCheck = System.currentTimeMillis();
            // 其余有视图的：每 10 分钟查一次（刷新失败、被手动删掉、和底表不同步都能发现）
            for (MetricMv r : mvMapper.selectList(new LambdaQueryWrapper<MetricMv>().in(MetricMv::getStatus, "ready", "stale", "failed")
                    .isNotNull(MetricMv::getMvName).select(MetricMv::getId, MetricMv::getMetricId))) {
                Long id = r.getId();
                enqueue("status:" + r.getMetricId(), () -> checkStatusById(id));
            }
            // 对账：每个指标都过一遍（只读库，口径没变的不会动数据源）
            for (MetricDef m : metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().select(MetricDef::getId))) {
                Long id = m.getId();
                enqueue("sync:" + id, () -> sync(id));
            }
            for (MetricMv r : mvMapper.selectList(new LambdaQueryWrapper<MetricMv>().select(MetricMv::getId, MetricMv::getMetricId))) {
                Long id = r.getMetricId();
                if (metricMapper.selectById(id) == null) enqueue("sync:" + id, () -> sync(id));
            }
        } catch (Exception e) {
            log.warn("metric mv tick failed: {}", e.getMessage());
        }
    }

    private void enqueueSpace(String spaceId) {
        for (MetricDef m : metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId).select(MetricDef::getId))) {
            Long id = m.getId();
            enqueue("sync:" + id, () -> sync(id));
        }
    }

    /** 让指标的视图和指标当前的口径一致：该建的建、该重建的重建、该删的删 */
    void sync(Long metricId) {
        synchronized (lock(metricId)) {
            MetricDef m = metricMapper.selectById(metricId);
            MetricMv row = byMetric(metricId);
            if (m == null) {
                if (row != null) {
                    dropView(row.getPluginId(), row.getMvDatabase(), row.getMvName());
                    mvMapper.deleteById(row.getId());
                }
                return;
            }
            ToolPlugin p = effectivePlugin(m);
            Gate g = gate(m, p);
            if (g != null) {
                if (row != null) {
                    if (row.getMvName() != null && LIVE.contains(row.getStatus())) dropView(row.getPluginId(), row.getMvDatabase(), row.getMvName());
                    if ("off".equals(row.getStatus())) {
                        clearView(row);
                        mvMapper.updateById(row);
                    } else {
                        mvMapper.deleteById(row.getId());
                    }
                }
                return;
            }
            if (row != null && "off".equals(row.getStatus())) return;
            String hash = hashOf(m, p, row == null ? null : row.getCustomDims());
            if (row != null && hash.equals(row.getCaliberHash()) && !"pending".equals(row.getStatus())) return;
            // 自动建只管新指标；已经建过的，口径变了一律重建（旧视图对新口径没用）
            if (row == null && !Boolean.TRUE.equals(config(m.getSpaceId()).getAutoCreate())) return;
            build(m, p, row, null, null, null, true);
        }
    }

    // ================================================================== 建视图

    private ObjectNode request(MetricDef m, ToolPlugin p, MetricMvConfig c, String refresh, JsonNode dims) {
        ObjectNode body = Json.obj();
        body.set("server", mcpService.executorSpec(p));
        body.set("metric", metricBody(m));
        ObjectNode opt = body.putObject("options");
        opt.put("max_dims", c.getMaxDims());
        opt.put("ndv_limit", c.getNdvLimit());
        opt.put("refresh", validRefresh(refresh) ? refresh : c.getRefresh());
        if (dims != null && dims.isArray() && dims.size() > 0) opt.set("dims", dims);
        return body;
    }

    /** 生成方案并建视图（有旧视图时先删）。auto=true 时遵守「收益低不自动建」 */
    private MetricMv build(MetricDef m, ToolPlugin p, MetricMv row, JsonNode customDims, String refresh, Long userId, boolean auto) {
        MetricMvConfig c = config(m.getSpaceId());
        if (row == null) {
            row = new MetricMv();
            row.setSpaceId(m.getSpaceId());
            row.setMetricId(m.getId());
            row.setStatus("pending");
            row.setRefresh(c.getRefresh());
            mvMapper.insert(row);
        }
        if (customDims != null) row.setCustomDims(customDims.isArray() && customDims.size() > 0 ? customDims : null);
        if (refresh != null) row.setRefresh(refresh);
        if (!validRefresh(row.getRefresh())) row.setRefresh(c.getRefresh());
        String oldName = row.getMvName(), oldDb = row.getMvDatabase();
        Long oldPlugin = row.getPluginId();
        boolean hadView = oldName != null && LIVE.contains(row.getStatus());

        ObjectNode body = request(m, p, c, row.getRefresh(), row.getCustomDims());
        row.setPluginId(p.getId());
        row.setEngine(lower(p.getDsType()));
        row.setUpdatedBy(userId);
        row.setCaliberHash(hashOf(m, p, row.getCustomDims()));
        JsonNode plan;
        try {
            plan = executor.post("/metrics/mv/plan", body, 300);
        } catch (Exception e) {
            row.setStatus(hadView ? row.getStatus() : "failed");
            row.setMessage("生成物化视图方案失败：" + e.getMessage());
            row.setCaliberHash(null);  // 下次对账再试
            mvMapper.updateById(row);
            return row;
        }
        if (!plan.path("supported").asBoolean(false)) {
            if (hadView) dropView(oldPlugin, oldDb, oldName);
            clearView(row);
            row.setStatus("unsupported");
            row.setMessage(plan.path("reason").asText("这个口径没法建物化视图"));
            if (plan.path("retryable").asBoolean(false)) row.setCaliberHash(null);
            mvMapper.updateById(row);
            return row;
        }
        applyPlan(row, plan);
        long est = plan.path("est_rows_30d").asLong(0), base = plan.path("base_rows_30d").asLong(0);
        if (auto && Boolean.TRUE.equals(c.getSkipLowGain()) && est > 0 && base > 0 && est > base * 0.8) {
            if (hadView) dropView(oldPlugin, oldDb, oldName);
            row.setMvName(null);
            row.setMvDatabase(null);
            clearRuntime(row);
            row.setStatus("skipped");
            row.setMessage(String.format("最近 30 天视图行数约为底表的 %d%%，建了也快不了多少，按设置没有自动建；需要的话可以手动建", Math.round(est * 100.0 / base)));
            mvMapper.updateById(row);
            return row;
        }
        body.set("plan", plan);
        body.put("replace", true);
        if (hadView && (!Objects.equals(oldName, row.getMvName()) || !Objects.equals(oldDb, row.getMvDatabase()) || !Objects.equals(oldPlugin, p.getId()))) {
            if (Objects.equals(oldPlugin, p.getId())) {
                body.putArray("drop_first").addObject().put("mv_name", oldName).put("mv_database", oldDb);
            } else {
                dropView(oldPlugin, oldDb, oldName);
            }
        }
        JsonNode r;
        try {
            r = executor.post("/metrics/mv/create", body, 900);
        } catch (Exception e) {
            row.setStatus("failed");
            row.setMessage("建物化视图失败：" + e.getMessage());
            mvMapper.updateById(row);
            return row;
        }
        clearRuntime(row);
        if (r.path("created").asBoolean(false)) {
            row.setStatus("building");
            row.setMessage(null);
        } else {
            row.setStatus("failed");
            row.setMessage(r.path("error").asText(r.path("reason").asText("建物化视图失败")));
        }
        mvMapper.updateById(row);
        log.info("metric {} mv {}.{} -> {}", m.getId(), row.getMvDatabase(), row.getMvName(), row.getStatus());
        return row;
    }

    private void applyPlan(MetricMv row, JsonNode plan) {
        row.setMvName(plan.path("mv_name").asText(null));
        row.setMvDatabase(plan.path("mv_database").asText(null));
        row.setBaseTable(plan.path("base_table").asText(null));
        row.setTimeColumn(plan.path("time_column").asText(null));
        row.setTimeKind(plan.path("time_kind").asText(null));
        row.setDims(plan.path("dims").isArray() ? plan.get("dims") : Json.arr());
        ObjectNode info = Json.obj();
        for (String k : List.of("candidates", "distinct", "aggs", "conds", "notes", "est_rows_30d", "base_rows_30d", "partitioned", "engine")) {
            if (plan.has(k)) info.set(k, plan.get(k));
        }
        row.setPlan(info);
        row.setDefinition(plan.path("definition").asText(null));
        row.setDdl(plan.path("ddl").asText(null));
    }

    private static void clearRuntime(MetricMv row) {
        row.setRowsCount(null);
        row.setBaseRows(null);
        row.setLastRefreshAt(null);
        row.setVerify(null);
        row.setVerifiedAt(null);
        row.setCheckedAt(null);
    }

    private static void clearView(MetricMv row) {
        row.setMvName(null);
        row.setMvDatabase(null);
        row.setBaseTable(null);
        row.setDims(null);
        row.setPlan(null);
        row.setDefinition(null);
        row.setDdl(null);
        row.setCaliberHash(null);
        clearRuntime(row);
    }

    // ================================================================== 状态与验证

    private void checkStatusById(Long rowId) {
        MetricMv row = mvMapper.selectById(rowId);
        if (row != null) checkStatus(row);
    }

    private MetricMv checkStatus(MetricMv row) {
        synchronized (lock(row.getMetricId())) {
            row = mvMapper.selectById(row.getId());
            if (row == null || row.getMvName() == null || !LIVE.contains(row.getStatus())) return row;
            ToolPlugin p = plugin(row.getPluginId());
            if (p == null) {
                row.setStatus("failed");
                row.setMessage("指标的数据源已被删除");
                mvMapper.updateById(row);
                return row;
            }
            JsonNode s;
            try {
                ObjectNode body = Json.obj();
                body.set("server", mcpService.executorSpec(p));
                body.put("mv_database", row.getMvDatabase());
                body.put("mv_name", row.getMvName());
                body.put("base_table", row.getBaseTable());
                s = executor.post("/metrics/mv/status", body, 120);
            } catch (Exception e) {
                log.debug("mv status of metric {} failed: {}", row.getMetricId(), e.getMessage());
                return row;
            }
            String prev = row.getStatus();
            switch (s.path("state").asText("unknown")) {
                case "building", "ready", "stale" -> {
                    row.setStatus(s.path("state").asText());
                    row.setMessage(null);
                }
                case "failed" -> {
                    row.setStatus("failed");
                    row.setMessage(s.path("error").asText("视图刷新失败"));
                }
                case "missing" -> {
                    row.setStatus("failed");
                    row.setMessage("数据源里找不到这个视图（可能被手动删掉了）：点「重建」重新创建");
                }
                default -> {
                    // 查不到状态（数据源暂时连不上等）：保持原样
                }
            }
            if (s.hasNonNull("rows")) row.setRowsCount(s.get("rows").asLong());
            if (s.hasNonNull("base_rows")) row.setBaseRows(s.get("base_rows").asLong());
            if (s.hasNonNull("last_refresh_ago_s")) row.setLastRefreshAt(LocalDateTime.now().minusSeconds(Math.max(0, s.get("last_refresh_ago_s").asLong())));
            row.setCheckedAt(LocalDateTime.now());
            mvMapper.updateById(row);
            if ("ready".equals(row.getStatus()) && !"ready".equals(prev) && row.getVerify() == null) {
                Long metricId = row.getMetricId();
                enqueue("verify:" + metricId, () -> verifyQuietly(metricId));
            }
            return row;
        }
    }

    private void verifyQuietly(Long metricId) {
        try {
            MetricDef m = metricMapper.selectById(metricId);
            MetricMv row = byMetric(metricId);
            if (m != null && row != null && row.getMvName() != null && "ready".equals(row.getStatus())) doVerify(m, row);
        } catch (Exception e) {
            log.warn("auto verify mv of metric {} failed: {}", metricId, e.getMessage());
        }
    }

    private MetricMv doVerify(MetricDef m, MetricMv row) {
        ToolPlugin p = plugin(row.getPluginId());
        BizException.check(p != null, "指标的数据源已被删除");
        ObjectNode body = Json.obj();
        body.set("server", mcpService.executorSpec(p));
        body.set("metric", metricBody(m));
        ObjectNode mv = body.putObject("mv");
        mv.put("mv_name", row.getMvName());
        mv.put("time_kind", row.getTimeKind());
        mv.set("dims", row.getDims() == null ? Json.arr() : row.getDims());
        JsonNode r = executor.post("/metrics/mv/verify", body, 600);
        synchronized (lock(row.getMetricId())) {
            MetricMv cur = byMetric(row.getMetricId());
            if (cur == null || !Objects.equals(cur.getMvName(), row.getMvName())) return cur;
            cur.setVerify(r);
            cur.setVerifiedAt(LocalDateTime.now());
            mvMapper.updateById(cur);
            return cur;
        }
    }

    // ================================================================== 清理（数据源 / 空间删除）

    /** 数据源删除前：删掉建在它上面的视图和记录（之后对账会按新的数据源重新判断） */
    public void dropForPlugin(Long pluginId) {
        for (MetricMv r : mvMapper.selectList(new LambdaQueryWrapper<MetricMv>().eq(MetricMv::getPluginId, pluginId))) {
            synchronized (lock(r.getMetricId())) {
                if (r.getMvName() != null && LIVE.contains(r.getStatus())) dropView(pluginId, r.getMvDatabase(), r.getMvName());
                mvMapper.deleteById(r.getId());
            }
        }
    }

    /** 空间删除前：尽力删掉这个空间建的所有视图（失败不影响删除空间） */
    public void dropAllForSpace(String spaceId) {
        for (MetricMv r : mvMapper.selectList(new LambdaQueryWrapper<MetricMv>().eq(MetricMv::getSpaceId, spaceId))) {
            if (r.getMvName() != null && LIVE.contains(r.getStatus())) dropView(r.getPluginId(), r.getMvDatabase(), r.getMvName());
        }
    }

    private boolean dropView(Long pluginId, String db, String name) {
        if (name == null || db == null) return true;
        ToolPlugin p = plugin(pluginId);
        if (p == null) {
            log.warn("cannot drop mv {}.{}: data source {} is gone", db, name, pluginId);
            return false;
        }
        try {
            ObjectNode body = Json.obj();
            body.set("server", mcpService.executorSpec(p));
            body.put("mv_database", db);
            body.put("mv_name", name);
            JsonNode r = executor.post("/metrics/mv/drop", body, 300);
            if (!r.path("ok").asBoolean(false)) log.warn("drop mv {}.{} failed: {}", db, name, r.path("error").asText());
            return r.path("ok").asBoolean(false);
        } catch (Exception e) {
            log.warn("drop mv {}.{} failed: {}", db, name, e.getMessage());
            return false;
        }
    }

    // ================================================================== 工具

    /** 不能建物化视图的原因；null = 可以建（口径支不支持要等执行器分析） */
    public Gate gate(MetricDef m, ToolPlugin p) {
        if (p == null) return new Gate("nosource", m.getPluginId() == null ? "空间里还没有可用的数据源" : "指标的数据源已被删除");
        String t = lower(p.getDsType());
        String label = DS_LABEL.getOrDefault(t, t);
        if (!OLAP.contains(t)) return new Gate("na", label + " 不是 OLAP 数据源，不提供物化加速");
        if ("clickhouse".equals(t)) return new Gate("unsupported", "ClickHouse 的物化视图不会自动改写查询，指标查询用不上它，GET 暂不自动创建");
        String transport = p.getTransport() == null ? "builtin" : p.getTransport();
        if (!"builtin".equals(transport)) return new Gate("unsupported", "这个数据源不是通过 GET 内置的 SQL 服务接入的，没法执行建物化视图的语句");
        if (!Boolean.TRUE.equals(p.getEnabled())) return new Gate("unsupported", "数据源已停用");
        if (!"active".equals(m.getStatus())) return new Gate("inactive", "指标没有启用（草稿 / 停用），启用后自动建");
        if (m.getCaliberSql() == null || m.getCaliberSql().isBlank()) return new Gate("unsupported", "指标还没有口径 SQL");
        return null;
    }

    private ToolPlugin effectivePlugin(MetricDef m) {
        return m.getPluginId() != null ? plugin(m.getPluginId()) : mcpService.defaultServer(m.getSpaceId());
    }

    private ToolPlugin plugin(Long id) {
        return id == null ? null : pluginMapper.selectById(id);
    }

    private MetricDef metric(String spaceId, Long id) {
        MetricDef m = id == null ? null : metricMapper.selectById(id);
        if (m == null || !m.getSpaceId().equals(spaceId)) throw BizException.notFound("指标");
        return m;
    }

    private static ObjectNode metricBody(MetricDef m) {
        ObjectNode o = Json.obj();
        o.put("id", m.getId());
        o.put("code", m.getCode());
        o.put("name", m.getName());
        o.put("caliber_sql", m.getCaliberSql() == null ? "" : m.getCaliberSql());
        o.put("time_column", m.getTimeColumn() == null ? "" : m.getTimeColumn());
        o.set("dimensions", m.getDimensions() == null ? Json.arr() : m.getDimensions());
        return o;
    }

    /** 口径指纹：数据源、口径 SQL（空白归一）、时间字段、维度、手选维度。变了就重建 */
    static String hashOf(MetricDef m, ToolPlugin p, JsonNode customDims) {
        String s = p.getId() + "|" + (m.getCaliberSql() == null ? "" : m.getCaliberSql().trim().replaceAll("\\s+", " ")) + "|"
                + (m.getTimeColumn() == null ? "" : m.getTimeColumn().trim()) + "|"
                + (m.getDimensions() == null ? "[]" : m.getDimensions().toString()) + "|"
                + (customDims == null ? "" : customDims.toString());
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))).substring(0, 40);
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private Object lock(Long metricId) {
        return locks.computeIfAbsent(metricId, k -> new Object());
    }

    private void enqueue(String key, Runnable job) {
        if (!queued.add(key)) return;
        worker.submit(() -> {
            queued.remove(key);
            try {
                job.run();
            } catch (Exception e) {
                log.warn("metric mv job {} failed: {}", key, e.getMessage());
            }
        });
    }

    private static String lower(String s) {
        return s == null ? "" : s.trim().toLowerCase();
    }

    /** 给前端的数组（ArrayNode）小工具 */
    public static ArrayNode toArray(List<ObjectNode> list) {
        ArrayNode a = Json.arr();
        list.forEach(a::add);
        return a;
    }
}
