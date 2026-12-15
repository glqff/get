package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.AuthInterceptor;
import com.get.auth.Perm;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.MetricOpsEntities.MetricCandidate;
import com.get.entity.MetricOpsEntities.MetricTask;
import com.get.entity.MetricOpsEntities.MetricTaskRun;
import com.get.entity.OpsEntities.MessageChannel;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.entity.SpaceMember;
import com.get.entity.User;
import com.get.mapper.CoreMappers.UserMapper;
import com.get.mapper.Mappers.MessageChannelMapper;
import com.get.mapper.Mappers.MetricDefMapper;
import com.get.mapper.MetricOpsMappers.MetricTaskMapper;
import com.get.mapper.MetricOpsMappers.MetricTaskRunMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * 指标的两类定时推送（飞书 / 钉钉 / 企业微信，卡片 = 摘要 + 表格 + 折线 / 柱状图）：
 * <ul>
 *   <li>governance 指标治理推送：用户给自己负责的域建监控任务，每天推送这个域的指标治理日报——昨天自动解析的结果
 *       （新登记、同口径跳过、与相似指标区分命名）、昨天被问最多的指标、待治理的问题（缺口径 SQL、缺时间字段、索引失败、
 *       草稿待确认、长期没人问、疑似重名）、近 7 天被问次数走势；</li>
 *   <li>alert 指标阈值定时任务：按 cron 定时取指标最近 N 天的按天数据（可按一个维度拆分），最新一天的值（或较前一天的变化）
 *       超过阈值就推送卡片；也可以设成每次都推送。取数以任务创建人的身份经过数据过滤 Harness。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MetricTaskService {
    public static final Set<String> KINDS = Set.of("governance", "alert");
    private static final Set<String> OPS = Set.of("gt", "gte", "lt", "lte");
    private static final Set<String> MODES = Set.of("value", "dod_pct");
    private static final List<String> SECTIONS = List.of("overview", "autoParse", "usage", "issues", "reports", "chart");
    private static final Map<String, String> OP_TEXT = Map.of("gt", ">", "gte", "≥", "lt", "<", "lte", "≤");
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final MetricTaskMapper taskMapper;
    private final MetricTaskRunMapper runMapper;
    private final MetricDefMapper metricMapper;
    private final MessageChannelMapper channelMapper;
    private final UserMapper userMapper;
    private final MetricAutoParseService autoParse;
    private final MetricService metricService;
    private final ChannelService channelService;
    private final McpService mcpService;
    private final HarnessService harnessService;
    private final SpaceService spaceService;
    private final AuthInterceptor authInterceptor;
    private final ExecutorClient executor;
    private final JdbcTemplate jdbc;
    private final ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "metric-task");
        t.setDaemon(true);
        return t;
    });
    private final Set<Long> running = ConcurrentHashMap.newKeySet();

    /** 一次执行的产物：卡片、是否触发阈值、是否该推送、一句话摘要 */
    public record Outcome(ObjectNode card, boolean triggered, boolean push, String summary) {}

    // ================================================================== 增删改查

    public List<MetricTask> list(String spaceId, String kind) {
        LambdaQueryWrapper<MetricTask> w = new LambdaQueryWrapper<MetricTask>().eq(MetricTask::getSpaceId, spaceId);
        if (kind != null && !kind.isBlank()) w.eq(MetricTask::getKind, kind);
        return taskMapper.selectList(w.orderByDesc(MetricTask::getId));
    }

    public MetricTask get(String spaceId, Long id) {
        MetricTask t = id == null ? null : taskMapper.selectById(id);
        if (t == null || !t.getSpaceId().equals(spaceId)) throw BizException.notFound("指标任务");
        return t;
    }

    /** 由请求体组出一个任务（不落库）；id 不为空时在已有任务上合并 */
    public MetricTask fromBody(String spaceId, MetricTask base, JsonNode b) {
        BizException.check(b != null && b.isObject(), "请求体格式错误");
        MetricTask t = base == null ? new MetricTask() : base;
        if (base == null) {
            String kind = b.path("kind").asText("");
            BizException.check(KINDS.contains(kind), "任务类型只能是 governance（治理推送）或 alert（阈值定时任务）");
            t.setKind(kind);
            t.setSpaceId(spaceId);
            t.setEnabled(true);
        }
        if (b.has("name")) t.setName(b.path("name").asText("").trim());
        BizException.check(t.getName() != null && !t.getName().isBlank() && t.getName().length() <= 128, "请填写任务名称（128 字以内）");
        if (b.has("cron")) t.setCron(b.path("cron").asText("").trim().replaceAll("\\s+", " "));
        BizException.check(t.getCron() != null && t.getCron().split(" ").length == 5, "推送时间需要 5 段 cron（分 时 日 月 周），例如 0 9 * * * 表示每天 9:00");
        EvalService.nextFire(t.getCron(), LocalDateTime.now());
        if (b.has("enabled")) t.setEnabled(b.path("enabled").asBoolean(true));
        if (b.has("channelId")) t.setChannelId(b.path("channelId").asText("").trim());
        BizException.check(t.getChannelId() != null && !t.getChannelId().isBlank(), "请选择推送到哪个消息通道");
        channelService.get(spaceId, t.getChannelId());
        if (b.has("chatId")) t.setChatId(blankToNull(b.path("chatId").asText("")));

        ObjectNode cfg = t.getConfig() != null && t.getConfig().isObject() ? (ObjectNode) t.getConfig().deepCopy() : Json.obj();
        if (b.path("config").isObject()) cfg.setAll((ObjectNode) b.get("config"));
        if ("governance".equals(t.getKind())) {
            if (b.has("domain")) t.setDomain(blankToNull(b.path("domain").asText("")));
            t.setMetricId(null);
            List<String> secs = Json.strings(cfg.path("sections")).stream().filter(SECTIONS::contains).toList();
            cfg.set("sections", Json.arr(secs.isEmpty() ? SECTIONS : secs));
            // 低频报表：多少天没人打开算低频（7~365，默认 30）
            cfg.put("reportIdleDays", clamp(cfg.path("reportIdleDays").asInt(30), 7, 365));
        } else {
            if (b.has("metricId")) t.setMetricId(b.path("metricId").isNumber() ? b.get("metricId").asLong() : null);
            BizException.check(t.getMetricId() != null, "请选择要监控的指标");
            MetricDef m = metricMapper.selectById(t.getMetricId());
            BizException.check(m != null && m.getSpaceId().equals(spaceId), "监控的指标不存在");
            t.setDomain(m.getDomain());
            String custom = cfg.path("customSql").asText("").trim();
            if (!custom.isEmpty()) {
                BizException.check(custom.contains("{start}") && custom.contains("{end}"), "自定义取数 SQL 需要用 {start} 和 {end} 表示日期区间，输出 dt、value（可选 dim）三列");
            } else {
                BizException.check(m.getCaliberSql() != null && !m.getCaliberSql().isBlank(), "指标「" + m.getName() + "」还没有口径 SQL，先补上口径，或填写自定义取数 SQL");
            }
            String dim = cfg.path("dimension").asText("").trim();
            BizException.check(dim.isEmpty() || dim.matches("^[A-Za-z_][A-Za-z0-9_.]{0,127}$"), "拆分维度只能是字段名");
            cfg.put("dimension", dim);
            cfg.put("topN", clamp(cfg.path("topN").asInt(10), 1, 50));
            cfg.put("windowDays", clamp(cfg.path("windowDays").asInt(14), 3, 90));
            String mode = cfg.path("mode").asText("value");
            cfg.put("mode", MODES.contains(mode) ? mode : "value");
            String op = cfg.path("op").asText("gt");
            cfg.put("op", OPS.contains(op) ? op : "gt");
            BizException.check(cfg.path("threshold").isNumber() || cfg.path("threshold").asText("").matches("^-?\\d+(\\.\\d+)?$"), "请填写阈值（数字）");
            cfg.put("threshold", Double.parseDouble(cfg.path("threshold").asText()));
            cfg.put("evalDay", "yesterday".equals(cfg.path("evalDay").asText()) ? "yesterday" : "latest");
            cfg.put("chartType", "bar".equals(cfg.path("chartType").asText()) ? "bar" : "line");
            cfg.put("pushWhen", "always".equals(cfg.path("pushWhen").asText()) ? "always" : "triggered");
        }
        t.setConfig(cfg);
        return t;
    }

    public MetricTask create(String spaceId, JsonNode b, Long userId) {
        MetricTask t = fromBody(spaceId, null, b);
        t.setOwnerId(userId);
        t.setNextRunAt(Boolean.TRUE.equals(t.getEnabled()) ? EvalService.nextFire(t.getCron(), LocalDateTime.now()) : null);
        t.setCreatedAt(LocalDateTime.now());
        taskMapper.insert(t);
        return t;
    }

    public MetricTask update(MetricTask cur, JsonNode b) {
        MetricTask t = fromBody(cur.getSpaceId(), cur, b);
        t.setNextRunAt(Boolean.TRUE.equals(t.getEnabled()) ? EvalService.nextFire(t.getCron(), LocalDateTime.now()) : null);
        taskMapper.updateById(t);
        return t;
    }

    public void delete(MetricTask t) {
        runMapper.delete(new LambdaQueryWrapper<MetricTaskRun>().eq(MetricTaskRun::getTaskId, t.getId()));
        taskMapper.deleteById(t.getId());
    }

    public List<MetricTaskRun> runs(Long taskId, int limit) {
        return runMapper.selectList(new LambdaQueryWrapper<MetricTaskRun>().eq(MetricTaskRun::getTaskId, taskId)
                .orderByDesc(MetricTaskRun::getId).last("limit " + Math.max(1, Math.min(limit, 100))));
    }

    // ================================================================== 定时

    @Scheduled(initialDelay = 75_000, fixedDelay = 60_000)
    public void tick() {
        try {
            LocalDateTime now = LocalDateTime.now();
            List<MetricTask> due = taskMapper.selectList(new LambdaQueryWrapper<MetricTask>().eq(MetricTask::getEnabled, true)
                    .isNotNull(MetricTask::getNextRunAt).le(MetricTask::getNextRunAt, now));
            for (MetricTask t : due) {
                LocalDateTime next = null;
                try {
                    next = EvalService.nextFire(t.getCron(), now);
                } catch (Exception e) {
                    log.warn("metric task {} has invalid cron '{}'", t.getId(), t.getCron());
                }
                taskMapper.update(null, new LambdaUpdateWrapper<MetricTask>().eq(MetricTask::getId, t.getId()).set(MetricTask::getNextRunAt, next));
                if (!running.add(t.getId())) continue;
                pool.submit(() -> {
                    try {
                        execute(t, "schedule");
                    } catch (Exception e) {
                        log.warn("scheduled metric task {} failed: {}", t.getId(), e.getMessage());
                    } finally {
                        running.remove(t.getId());
                    }
                });
            }
        } catch (Exception e) {
            log.warn("metric task tick failed: {}", e.getMessage());
        }
    }

    // ================================================================== 执行

    /** 执行一次并按规则推送（手动推送时不管有没有触发阈值都推），记录执行结果 */
    public MetricTaskRun execute(MetricTask t, String trigger) {
        long t0 = System.currentTimeMillis();
        MetricTaskRun run = new MetricTaskRun();
        run.setTaskId(t.getId());
        run.setSpaceId(t.getSpaceId());
        run.setTriggerType(trigger);
        run.setStartedAt(LocalDateTime.now());
        run.setTriggered(false);
        try {
            Outcome o = build(t);
            run.setCard(o.card());
            run.setTriggered(o.triggered());
            run.setSummary(MetricAutoParseService.trim(o.summary(), 1000));
            if (o.push() || "manual".equals(trigger)) {
                MessageChannel ch = channelService.get(t.getSpaceId(), t.getChannelId());
                channelService.sendCard(ch, t.getChatId(), o.card());
                run.setStatus("sent");
            } else {
                run.setStatus("quiet");
            }
        } catch (Exception e) {
            run.setStatus("failed");
            run.setError(MetricAutoParseService.trim(e.getMessage() == null ? e.toString() : e.getMessage(), 2000));
        }
        run.setDurationMs(System.currentTimeMillis() - t0);
        runMapper.insert(run);
        String msg = "failed".equals(run.getStatus()) ? run.getError() : run.getSummary();
        taskMapper.update(null, new LambdaUpdateWrapper<MetricTask>().eq(MetricTask::getId, t.getId())
                .set(MetricTask::getLastRunAt, run.getStartedAt()).set(MetricTask::getLastStatus, run.getStatus())
                .set(MetricTask::getLastMessage, MetricAutoParseService.trim(msg, 1000)));
        return run;
    }

    /** 预览：取数、判断、组卡片，再按通道类型渲染出实际会发出的消息体；不发送、不记录 */
    public ObjectNode preview(MetricTask t) {
        Outcome o = build(t);
        MessageChannel ch = channelService.get(t.getSpaceId(), t.getChannelId());
        ObjectNode out = Json.obj();
        out.set("card", o.card());
        out.put("triggered", o.triggered());
        out.put("push", o.push());
        out.put("summary", o.summary());
        out.put("channelType", ch.getType());
        out.put("channelName", ch.getName());
        try {
            out.set("render", channelService.renderCard(ch.getType(), o.card()));
        } catch (Exception e) {
            out.put("renderError", e.getMessage());
        }
        return out;
    }

    public Outcome build(MetricTask t) {
        return "governance".equals(t.getKind()) ? buildGovernance(t) : buildAlert(t);
    }

    // ------------------------------------------------------------------ 阈值定时任务

    private Outcome buildAlert(MetricTask t) {
        String spaceId = t.getSpaceId();
        MetricDef m = t.getMetricId() == null ? null : metricMapper.selectById(t.getMetricId());
        BizException.check(m != null && m.getSpaceId().equals(spaceId), "监控的指标已被删除");
        metricService.markUsed(m.getId());  // 定时任务取数（含预览）算一次使用
        JsonNode cfg = t.getConfig() == null ? Json.obj() : t.getConfig();
        String dim = cfg.path("dimension").asText("");
        int window = clamp(cfg.path("windowDays").asInt(14), 3, 90);
        String mode = cfg.path("mode").asText("value");
        String op = cfg.path("op").asText("gt");
        double th = cfg.path("threshold").asDouble(0);
        boolean yesterday = "yesterday".equals(cfg.path("evalDay").asText());
        String unit = m.getUnit() == null ? "" : m.getUnit();

        LocalDate end = yesterday ? LocalDate.now().minusDays(1) : LocalDate.now();
        LocalDate start = end.minusDays(window);
        ToolPlugin p = plugin(spaceId, m);
        Owner owner = owner(spaceId, t.getOwnerId());
        ObjectNode req = Json.obj();
        req.set("server", mcpService.executorSpec(p));
        req.set("metric", Json.obj().put("name", m.getName()).put("caliber_sql", nz(m.getCaliberSql())).put("time_column", nz(m.getTimeColumn()))
                .set("source_tables", m.getSourceTables() == null ? Json.arr() : m.getSourceTables()));
        req.put("start", start.toString());
        req.put("end", end.toString());
        req.put("dimension", dim);
        req.put("custom_sql", cfg.path("customSql").asText(""));
        req.set("harness", owner.harness());
        req.set("user", owner.user());
        req.put("max_rows", 5000);
        JsonNode r = executor.post("/metrics/series", req, 180);
        BizException.check(r.path("ok").asBoolean(), "取数失败：" + r.path("error").asText("未知错误"));
        // 维度在卡片里显示字段注释（如「收货省份」），没有注释时显示字段名
        String dimLabel = r.path("dim_label").asText("").isBlank() ? dim : r.path("dim_label").asText();

        // 列：dt、[dim]、value（按名字找，找不到按位置）
        List<String> cols = new ArrayList<>();
        for (JsonNode c : r.path("columns")) cols.add((c.isObject() ? c.path("name").asText() : c.asText()).toLowerCase());
        int iDt = cols.indexOf("dt") >= 0 ? cols.indexOf("dt") : 0;
        int iVal = cols.indexOf("value") >= 0 ? cols.indexOf("value") : cols.size() - 1;
        int iDim = cols.indexOf("dim");
        Map<String, TreeMap<String, Double>> byDim = new LinkedHashMap<>();
        TreeMap<String, Double> total = new TreeMap<>();
        for (JsonNode row : r.path("rows")) {
            String d = day(row.path(iDt).asText(""));
            Double v = num(row.path(iVal));
            if (d == null || v == null) continue;
            if (!dim.isEmpty() && iDim >= 0) {
                String k = row.path(iDim).isNull() ? "（空）" : row.path(iDim).asText("（空）");
                byDim.computeIfAbsent(k, x -> new TreeMap<>()).merge(d, v, Double::sum);
            }
            total.merge(d, v, Double::sum);
        }

        String cond = "dod_pct".equals(mode) ? "较前一天变化 " + OP_TEXT.get(op) + " " + fmt(th) + "%" : OP_TEXT.get(op) + " " + fmt(th) + unit;
        String evalDate = yesterday ? end.toString() : (total.isEmpty() ? end.toString() : total.lastKey());
        ObjectNode card = Json.obj();
        String now = LocalDateTime.now().format(MINUTE);
        card.put("footer", "GET · 指标定时任务「" + t.getName() + "」· " + now);
        card.put("link", link("/metrics?tab=alert"));
        ArrayNode tables = Json.arr();
        boolean triggered;
        StringBuilder sum = new StringBuilder();
        sum.append("**").append(m.getName()).append("**").append(m.getDomain() == null ? "" : "（" + m.getDomain() + "）")
                .append(" · 判断日期 ").append(evalDate).append("\n");

        if (total.isEmpty()) {
            triggered = false;
            sum.append("最近 ").append(window).append(" 天没有取到数据，请检查数据是否已经产出。");
        } else if (dim.isEmpty()) {
            Double latest = total.get(evalDate);
            String prevDate = total.lowerKey(evalDate);
            Double prev = prevDate == null ? null : total.get(prevDate);
            Double chg = pct(latest, prev);
            triggered = latest != null && hit(mode, op, th, latest, chg);
            sum.append("最新值 **").append(latest == null ? "—" : fmt(latest) + unit).append("**");
            if (chg != null) sum.append("，较前一天 ").append(signed(chg)).append("（前一天 ").append(fmt(prev)).append(unit).append("）");
            sum.append("\n条件：").append("dod_pct".equals(mode) ? "" : m.getName() + " ").append(cond).append(" → ")
                    .append(triggered ? "**已触发**" : "未触发");
            ArrayNode rows = Json.arr();
            List<String> days = new ArrayList<>(total.headMap(evalDate, true).keySet());
            List<String> shown = days.subList(Math.max(0, days.size() - window), days.size());
            for (int i = shown.size() - 1; i >= 0; i--) {
                String d = shown.get(i);
                Double v = total.get(d), pv = total.lowerKey(d) == null ? null : total.get(total.lowerKey(d));
                Double c = pct(v, pv);
                boolean h = hit(mode, op, th, v, c);
                rows.add(Json.obj().put("dt", d).put("value", round(v)).put("chg", c == null ? "—" : signed(c))
                        .set("status", tag(h ? "超阈值" : "正常", h ? "red" : "green")));
            }
            tables.add(table("最近 " + shown.size() + " 天", List.of(col("dt", "日期", "text"), numCol("value", m.getName(), unit, prec(shown.stream().map(total::get).toList())),
                    col("chg", "较前一天", "text"), col("status", "状态", "tag")), rows));
            ObjectNode chart = chart(cfg.path("chartType").asText("line"), m.getName() + " 近 " + shown.size() + " 天", unit,
                    shown.stream().map(MetricTaskService::shortDay).toList(),
                    List.of(series(m.getName(), shown.stream().map(total::get).toList())));
            if ("value".equals(mode)) {
                chart.put("threshold", th);
                chart.put("threshold_label", "阈值 " + fmt(th) + unit);
            }
            card.set("chart", chart);
        } else {
            // 按维度拆分：看判断日期这一天各维度的值，取前 N 个
            List<Object[]> ranked = new ArrayList<>();
            for (Map.Entry<String, TreeMap<String, Double>> e : byDim.entrySet()) {
                Double v = e.getValue().get(evalDate);
                String pd = e.getValue().lowerKey(evalDate);
                Double pv = pd == null ? null : e.getValue().get(pd);
                Double c = pct(v, pv);
                ranked.add(new Object[]{e.getKey(), v, c, v != null && hit(mode, op, th, v, c)});
            }
            ranked.sort(Comparator.comparing((Object[] x) -> !(Boolean) x[3]).thenComparing(x -> x[1] == null ? Double.MAX_VALUE : -(Double) x[1]));
            int topN = clamp(cfg.path("topN").asInt(10), 1, 50);
            List<Object[]> top = ranked.subList(0, Math.min(topN, ranked.size()));
            List<Object[]> hits = ranked.stream().filter(x -> (Boolean) x[3]).toList();
            triggered = !hits.isEmpty();
            sum.append("按「").append(dimLabel).append("」拆分共 ").append(ranked.size()).append(" 个，")
                    .append(triggered ? "**" + hits.size() + " 个满足条件**" : "没有满足条件的").append("（条件：")
                    .append("dod_pct".equals(mode) ? "" : m.getName() + " ").append(cond).append("）");
            if (triggered) {
                sum.append("\n").append(hits.stream().limit(5).map(x -> x[0] + " " + (x[1] == null ? "—" : fmt((Double) x[1]) + unit))
                        .collect(Collectors.joining("、"))).append(hits.size() > 5 ? " 等" : "");
            }
            ArrayNode rows = Json.arr();
            for (Object[] x : top) {
                boolean h = (Boolean) x[3];
                rows.add(Json.obj().put("dim", String.valueOf(x[0])).put("value", round((Double) x[1]))
                        .put("chg", x[2] == null ? "—" : signed((Double) x[2])).set("status", tag(h ? "超阈值" : "正常", h ? "red" : "green")));
            }
            tables.add(table(evalDate + " 各" + dimLabel + "（前 " + top.size() + "）", List.of(col("dim", dimLabel, "text"), numCol("value", m.getName(), unit, prec(top.stream().map(x -> (Double) x[1]).toList())),
                    col("chg", "较前一天", "text"), col("status", "状态", "tag")), rows));
            ObjectNode chart;
            if ("bar".equals(cfg.path("chartType").asText())) {
                chart = chart("bar", m.getName() + " · " + evalDate + " 各" + dimLabel, unit, top.stream().map(x -> String.valueOf(x[0])).toList(),
                        List.of(series(m.getName(), top.stream().map(x -> (Double) x[1]).toList())));
            } else {
                List<String> days = new ArrayList<>(total.headMap(evalDate, true).keySet());
                List<String> shown = days.subList(Math.max(0, days.size() - window), days.size());
                List<ObjectNode> ss = new ArrayList<>();
                for (Object[] x : top.subList(0, Math.min(5, top.size()))) {
                    TreeMap<String, Double> s = byDim.get(String.valueOf(x[0]));
                    ss.add(series(String.valueOf(x[0]), shown.stream().map(s::get).toList()));
                }
                chart = chart("line", m.getName() + " 近 " + shown.size() + " 天（前 " + ss.size() + " 个" + dimLabel + "）", unit,
                        shown.stream().map(MetricTaskService::shortDay).toList(), ss);
            }
            if ("value".equals(mode)) {
                chart.put("threshold", th);
                chart.put("threshold_label", "阈值 " + fmt(th) + unit);
            }
            card.set("chart", chart);
        }
        card.put("title", (triggered ? "【指标预警】" : "【指标日报】") + m.getName() + (triggered ? " " + cond : ""));
        card.put("level", triggered ? "alert" : "ok");
        card.put("summary", paragraphs(sum.toString()));
        card.set("tables", tables);
        boolean push = triggered || "always".equals(cfg.path("pushWhen").asText());
        String brief = total.isEmpty() ? "没有取到数据" : (triggered ? "已触发：" : "未触发：") + m.getName() + " " + cond;
        return new Outcome(card, triggered, push, brief);
    }

    private static boolean hit(String mode, String op, double th, Double v, Double chg) {
        Double x = "dod_pct".equals(mode) ? chg : v;
        if (x == null) return false;
        return switch (op) {
            case "gte" -> x >= th;
            case "lt" -> x < th;
            case "lte" -> x <= th;
            default -> x > th;
        };
    }

    // ------------------------------------------------------------------ 指标治理推送

    private Outcome buildGovernance(MetricTask t) {
        String spaceId = t.getSpaceId();
        String domain = t.getDomain();
        String scope = domain == null ? "全部域" : domain;
        LocalDate day = LocalDate.now().minusDays(1);
        Set<String> secs = new HashSet<>(Json.strings(t.getConfig() == null ? null : t.getConfig().path("sections")));
        if (secs.isEmpty()) secs.addAll(SECTIONS);

        LambdaQueryWrapper<MetricDef> w = new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId);
        if (domain != null) w.eq(MetricDef::getDomain, domain);
        List<MetricDef> metrics = metricMapper.selectList(w);
        Map<String, MetricDef> byCode = metrics.stream().collect(Collectors.toMap(MetricDef::getCode, x -> x, (a, b) -> a));
        LocalDateTime d0 = day.atStartOfDay(), d1 = day.plusDays(1).atStartOfDay();
        long active = metrics.stream().filter(x -> "active".equals(x.getStatus())).count();
        long draft = metrics.stream().filter(x -> "draft".equals(x.getStatus())).count();
        long disabled = metrics.stream().filter(x -> "disabled".equals(x.getStatus())).count();
        long added = metrics.stream().filter(x -> x.getCreatedAt() != null && !x.getCreatedAt().isBefore(d0) && x.getCreatedAt().isBefore(d1)).count();
        long changed = metrics.stream().filter(x -> x.getUpdatedAt() != null && !x.getUpdatedAt().isBefore(d0) && x.getUpdatedAt().isBefore(d1)
                && (x.getCreatedAt() == null || x.getCreatedAt().isBefore(d0))).count();

        // 昨天的自动解析（只看本域的：新登记 / 匹配到的指标在本域，或问数时给的定义属于本域）
        List<MetricCandidate> cands = autoParse.latestCandidates(spaceId, day).stream()
                .filter(c -> domain == null || domain.equals(c.getDomain())).toList();
        List<MetricCandidate> created = cands.stream().filter(c -> "created".equals(c.getDecision())).toList();
        long same = cands.stream().filter(c -> "same_exists".equals(c.getDecision()) && Boolean.TRUE.equals(c.getQualified())).count();
        long distinguished = created.stream().filter(c -> c.getSimilar() != null && c.getSimilar().size() > 0).count();
        long failedParse = cands.stream().filter(c -> "failed".equals(c.getDecision())).count();
        List<MetricCandidate> near = cands.stream().filter(c -> "below".equals(c.getDecision())).limit(5).toList();

        // 被问情况：近 7 天每天有多少次问数用到了本域指标；昨天每个指标被问了几次
        Map<String, Integer> perDay = new TreeMap<>();
        for (int i = 6; i >= 0; i--) perDay.put(day.minusDays(i).toString(), 0);
        Map<String, Integer> yCount = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT DATE(created_at) AS d, metric_codes FROM chat_turn WHERE space_id = ? AND created_at >= ? "
                + "AND created_at < ? AND status = 'success' AND metric_codes IS NOT NULL", spaceId, day.minusDays(6).atStartOfDay(), d1)) {
            JsonNode codes = Json.readQuiet(String.valueOf(r.get("metric_codes")));
            if (codes == null || !codes.isArray()) continue;
            String d = String.valueOf(r.get("d"));
            boolean any = false;
            for (JsonNode c : codes) {
                if (!byCode.containsKey(c.asText())) continue;
                any = true;
                if (d.equals(day.toString())) yCount.merge(c.asText(), 1, Integer::sum);
            }
            if (any) perDay.merge(d, 1, Integer::sum);
        }
        int asked = perDay.getOrDefault(day.toString(), 0);
        List<Map.Entry<String, Integer>> hot = yCount.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(5).toList();

        // 待治理
        ArrayNode issueRows = Json.arr();
        Map<String, Integer> issueCount = new LinkedHashMap<>();
        Map<String, List<MetricDef>> sameName = new HashMap<>();
        for (MetricDef x : metrics) sameName.computeIfAbsent(normName(x.getName()), k -> new ArrayList<>()).add(x);
        LocalDateTime weekAgo = LocalDateTime.now().minusDays(7);
        for (MetricDef x : metrics) {
            // 白名单里的指标不参与指标治理：待治理里不列它
            if (Boolean.TRUE.equals(x.getKeepForever())) continue;
            List<String[]> found = new ArrayList<>();
            if (x.getCleanupAt() != null) {
                long left = Math.max(0, java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(), x.getCleanupAt()));
                found.add(new String[]{"即将自动清理", "长期没人用，" + (left == 0 ? "今天" : left + " 天后（" + x.getCleanupAt() + "）")
                        + "移进回收站；还要用就在「指标管理 → 低频清理」里点「还要用」", "red"});
            }
            // 停用的指标只提醒「即将自动清理」，其余问题不再列
            if (!"disabled".equals(x.getStatus())) {
                if (blank(x.getCaliberSql())) found.add(new String[]{"缺口径 SQL", "补上口径 SQL，才能试跑、做阈值监控", "red"});
                // AI 登记 / 自动解析出来的复合指标没有选依赖：血缘断在它这里
                if ("composite".equals(x.getMetricType()) && (x.getDependsOn() == null || x.getDependsOn().isEmpty())) {
                    found.add(new String[]{"缺少依赖", "复合指标要关联参与计算的派生指标，在指标管理里编辑补上", "orange"});
                }
                if (blank(x.getTimeColumn())) found.add(new String[]{"缺时间字段", "补上时间字段，才能按天取数", "orange"});
                if (blank(x.getUnit())) found.add(new String[]{"缺单位", "补上单位（元、单、人……）", "neutral"});
                if ("failed".equals(x.getIndexStatus())) found.add(new String[]{"索引失败", "在指标管理里重建索引", "orange"});
                if ("draft".equals(x.getStatus())) found.add(new String[]{"草稿待确认", "确认口径后改为生效", "blue"});
                if ((x.getUseCount() == null || x.getUseCount() == 0) && x.getCreatedAt() != null && x.getCreatedAt().isBefore(weekAgo)) {
                    found.add(new String[]{"一周以上没人问", "确认是否还需要，不需要可以停用", "neutral"});
                }
                List<MetricDef> dup = sameName.getOrDefault(normName(x.getName()), List.of());
                if (dup.size() > 1) {
                    String other = dup.stream().filter(y -> !y.getId().equals(x.getId())).map(MetricDef::getCode).collect(Collectors.joining("、"));
                    found.add(new String[]{"疑似重名", "与 " + other + " 同名，确认口径后合并或改名区分", "red"});
                }
            }
            for (String[] f : found) {
                issueCount.merge(f[0], 1, Integer::sum);
                if (issueRows.size() < 30) {
                    ObjectNode row = Json.obj();
                    row.put("metric", x.getName() + "（" + x.getCode() + "）");
                    row.set("issue", tag(f[0], f[2]));
                    row.put("advice", f[1]);
                    issueRows.add(row);
                }
            }
        }
        int issues = issueCount.values().stream().mapToInt(Integer::intValue).sum();

        // 低频报表：超过 N 天没人打开的报表（看报表页、对外 AI 读取、推送都算打开）
        int idleDays = clamp(t.getConfig() == null ? 30 : t.getConfig().path("reportIdleDays").asInt(30), 7, 365);
        IdleReports idle = secs.contains("reports")
                ? idleReports(spaceId, domain == null ? null : byCode.keySet(), metrics.stream().map(MetricDef::getId).collect(Collectors.toSet()), idleDays)
                : null;

        StringBuilder sum = new StringBuilder();
        if (secs.contains("overview")) {
            sum.append("**").append(scope).append("** 共 ").append(metrics.size()).append(" 个指标（生效 ").append(active).append(" · 草稿 ")
                    .append(draft).append(" · 停用 ").append(disabled).append("）");
            long whitelisted = metrics.stream().filter(x -> Boolean.TRUE.equals(x.getKeepForever())).count();
            if (whitelisted > 0) sum.append("，其中白名单 ").append(whitelisted).append(" 个不参与治理");
            sum.append("，昨天新增 ").append(added).append(" 个、修改 ").append(changed).append(" 个。\n");
        }
        if (secs.contains("autoParse")) {
            sum.append("昨天自动解析：新登记 **").append(created.size()).append("** 个，已有同口径 ").append(same).append(" 个，")
                    .append("与相似指标区分命名 ").append(distinguished).append(" 个").append(failedParse > 0 ? "，解析失败 " + failedParse + " 个" : "").append("。\n");
        }
        if (secs.contains("usage")) {
            sum.append("昨天被问到 ").append(asked).append(" 次");
            if (!hot.isEmpty()) {
                sum.append("，最常问：").append(hot.stream().map(e -> byCode.get(e.getKey()).getName() + "（" + e.getValue() + " 次）").collect(Collectors.joining("、")));
            }
            sum.append("。\n");
        }
        if (secs.contains("issues")) {
            sum.append(issues == 0 ? "没有待治理的问题。" : "待治理 **" + issues + "** 项：" + issueCount.entrySet().stream()
                    .map(e -> e.getKey() + " " + e.getValue()).collect(Collectors.joining("、")) + "。");
            sum.append("\n");
        }
        if (idle != null) {
            String scopeNote = domain == null ? "" : "用到本域指标的";
            if (idle.count() == 0 && idle.drafts() == 0) {
                sum.append("低频报表：没有超过 ").append(idleDays).append(" 天没人打开的").append(scopeNote).append("报表。");
            } else {
                sum.append("低频报表：").append(scopeNote).append("已发布的报表有 **").append(idle.count()).append("** 张超过 ").append(idleDays).append(" 天没人打开");
                if (idle.drafts() > 0) sum.append("，另有 ").append(idle.drafts()).append(" 张草稿（只有作者自己看得到，在「我的报表」里）");
                sum.append("。确认不用了，作者或空间管理员可以在报表广场里删除");
                String plaza = link("/report-plaza");
                if (!plaza.isEmpty()) sum.append("：[去报表广场](").append(plaza).append(")");
                sum.append("。");
            }
        }

        ArrayNode tables = Json.arr();
        if (secs.contains("autoParse") && (!created.isEmpty() || !near.isEmpty())) {
            ArrayNode rows = Json.arr();
            for (MetricCandidate c : created) {
                List<String> similar = new ArrayList<>();
                if (c.getSimilar() != null) c.getSimilar().forEach(s -> similar.add(s.path("name").asText("")));
                similar.removeIf(String::isBlank);
                rows.add(Json.obj().put("name", c.getFinalName() == null ? c.getName() : c.getFinalName()).put("asks", c.getUv() + " 人 / " + c.getAskCount() + " 次")
                        .put("note", similar.isEmpty() ? "新口径" : "已与 " + String.join("、", similar) + " 区分命名").set("result", tag("新登记", "green")));
            }
            for (MetricCandidate c : near) {
                rows.add(Json.obj().put("name", c.getName()).put("asks", c.getUv() + " 人 / " + c.getAskCount() + " 次")
                        .put("note", "还没达到自动解析条件").set("result", tag("观察中", "neutral")));
            }
            tables.add(table("昨天自动解析", List.of(col("name", "指标", "text"), col("result", "结论", "tag"), col("asks", "提问", "text"),
                    col("note", "说明", "text")), rows));
        }
        if (secs.contains("issues") && issueRows.size() > 0) {
            tables.add(table("待治理", List.of(col("metric", "指标", "text"), col("issue", "问题", "tag"), col("advice", "建议", "text")), issueRows));
        }
        if (idle != null && idle.rows().size() > 0) {
            tables.add(table("低频报表（超过 " + idleDays + " 天没人打开" + (idle.count() > idle.rows().size() ? "，最久的 " + idle.rows().size() + " 张" : "") + "）",
                    List.of(col("title", "报表", "text"), col("author", "作者", "text"), col("last", "最后打开", "text"),
                            numCol("views", "累计打开", "次", 0), col("where", "位置", "text")), idle.rows()));
        }

        ObjectNode card = Json.obj();
        card.put("title", "【指标治理日报】" + scope + " · " + day);
        card.put("level", issues > 0 || failedParse > 0 || (idle != null && idle.count() > 0) ? "warn" : "ok");
        card.put("summary", paragraphs(sum.toString()));
        card.set("tables", tables);
        if (secs.contains("chart")) {
            card.set("chart", chart("line", scope + " 近 7 天指标被问次数", "次", perDay.keySet().stream().map(MetricTaskService::shortDay).toList(),
                    List.of(series("被问次数", perDay.values().stream().map(Integer::doubleValue).toList()))));
        }
        card.put("link", link("/metrics?tab=governance"));
        card.put("footer", "GET · 指标治理推送「" + t.getName() + "」· " + LocalDateTime.now().format(MINUTE));
        String brief = scope + "：新登记 " + created.size() + " 个，待治理 " + issues + " 项，昨天被问 " + asked + " 次"
                + (idle == null ? "" : "，低频报表 " + idle.count() + " 张");
        return new Outcome(card, false, true, brief);
    }

    /** 低频报表：rows 是推送表格里的行（最多 30 行，最久没人打开的在前），count 已发布的张数，drafts 草稿张数（只计数，不列标题） */
    private record IdleReports(ArrayNode rows, int count, int drafts) {}

    /**
     * 超过 days 天没人打开的报表：最近打开时间（没有打开记录时按创建时间）早于 days 天前。
     * domainCodes / domainIds 不为空时只看用到本域指标的报表：收藏组件看收藏所在问数回合用到的指标（没有回合时看收藏里记的指标），
     * 指标组件看它放进来的指标。
     */
    private IdleReports idleReports(String spaceId, Set<String> domainCodes, Set<Long> domainIds, int days) {
        LocalDateTime before = LocalDateTime.now().minusDays(days);
        List<Map<String, Object>> list = jdbc.queryForList("SELECT r.id, r.title, r.status, r.layout, r.view_count, r.last_viewed_at, r.created_at, "
                + "u.display_name, f.name AS folder_name FROM report r LEFT JOIN sys_user u ON u.id = r.owner_id "
                + "LEFT JOIN report_folder f ON f.id = r.folder_id AND f.space_id = r.space_id "
                + "WHERE r.space_id = ? AND COALESCE(r.last_viewed_at, r.created_at) < ? "
                + "ORDER BY COALESCE(r.last_viewed_at, r.created_at), r.id LIMIT 1000", spaceId, before);
        if (domainCodes != null) {
            // 报表 → 用到的指标编码 / id
            Map<Long, JsonNode> layouts = new LinkedHashMap<>();
            Set<Long> favIds = new HashSet<>();
            for (Map<String, Object> m : list) {
                JsonNode layout = Json.readQuiet(String.valueOf(m.get("layout")));
                layouts.put(((Number) m.get("id")).longValue(), layout);
                if (layout != null && layout.isArray()) {
                    for (JsonNode it : layout) if (it.path("favoriteId").asLong(0) > 0) favIds.add(it.path("favoriteId").asLong());
                }
            }
            Map<Long, Set<String>> favCodes = new HashMap<>();
            if (!favIds.isEmpty()) {
                String in = favIds.stream().map(String::valueOf).collect(Collectors.joining(","));
                Map<Long, Long> favTurn = new HashMap<>();
                for (Map<String, Object> f : jdbc.queryForList("SELECT id, turn_id, JSON_EXTRACT(payload, '$.metrics[*].code') AS codes FROM favorite "
                        + "WHERE space_id = ? AND id IN (" + in + ")", spaceId)) {
                    long fid = ((Number) f.get("id")).longValue();
                    Set<String> codes = favCodes.computeIfAbsent(fid, k -> new HashSet<>());
                    JsonNode c = f.get("codes") == null ? null : Json.readQuiet(String.valueOf(f.get("codes")));
                    if (c != null && c.isArray()) c.forEach(x -> codes.add(x.asText()));
                    if (f.get("turn_id") != null) favTurn.put(fid, ((Number) f.get("turn_id")).longValue());
                }
                if (!favTurn.isEmpty()) {
                    String turns = favTurn.values().stream().distinct().map(String::valueOf).collect(Collectors.joining(","));
                    Map<Long, JsonNode> turnCodes = new HashMap<>();
                    for (Map<String, Object> r : jdbc.queryForList("SELECT id, metric_codes FROM chat_turn WHERE space_id = ? AND id IN (" + turns + ") "
                            + "AND metric_codes IS NOT NULL", spaceId)) {
                        turnCodes.put(((Number) r.get("id")).longValue(), Json.readQuiet(String.valueOf(r.get("metric_codes"))));
                    }
                    favTurn.forEach((fid, tid) -> {
                        JsonNode c = turnCodes.get(tid);
                        if (c != null && c.isArray()) c.forEach(x -> favCodes.get(fid).add(x.asText()));
                    });
                }
            }
            list = list.stream().filter(m -> {
                JsonNode layout = layouts.get(((Number) m.get("id")).longValue());
                if (layout == null || !layout.isArray()) return false;
                for (JsonNode it : layout) {
                    Set<String> codes = favCodes.get(it.path("favoriteId").asLong(0));
                    if (codes != null && codes.stream().anyMatch(domainCodes::contains)) return true;
                    for (JsonNode mm : it.path("options").path("query").path("metrics")) {
                        if (domainIds.contains(mm.path("id").asLong(0)) || domainCodes.contains(mm.path("code").asText(""))) return true;
                    }
                }
                return false;
            }).toList();
        }
        ArrayNode rows = Json.arr();
        int count = 0, drafts = 0;
        LocalDate today = LocalDate.now();
        for (Map<String, Object> m : list) {
            if (!"published".equals(m.get("status"))) {
                drafts++;
                continue;
            }
            count++;
            if (rows.size() >= 30) continue;
            int views = m.get("view_count") == null ? 0 : ((Number) m.get("view_count")).intValue();
            LocalDateTime last = toTime(m.get("last_viewed_at")), created = toTime(m.get("created_at"));
            LocalDateTime since = last != null ? last : created;
            long ago = since == null ? 0 : java.time.temporal.ChronoUnit.DAYS.between(since.toLocalDate(), today);
            // 没打开过（累计 0 次）时说明是从哪天开始没人看：上线前的老报表从上线打开记录那天算，新报表从创建那天算
            String lastText = views == 0
                    ? "没人打开过（" + ago + " 天）"
                    : (since == null ? "-" : shortDay(since.toLocalDate().toString()) + "（" + ago + " 天前）");
            String folder = m.get("folder_name") == null ? null : String.valueOf(m.get("folder_name"));
            rows.add(Json.obj().put("title", String.valueOf(m.get("title"))).put("author", m.get("display_name") == null ? "已删除的用户" : String.valueOf(m.get("display_name")))
                    .put("last", lastText).put("views", views).put("where", folder == null ? "报表广场首页" : "文件夹「" + folder + "」"));
        }
        return new IdleReports(rows, count, drafts);
    }

    private static LocalDateTime toTime(Object o) {
        if (o == null) return null;
        if (o instanceof LocalDateTime x) return x;
        if (o instanceof java.sql.Timestamp x) return x.toLocalDateTime();
        try {
            return LocalDateTime.parse(String.valueOf(o).replace(' ', 'T'));
        } catch (Exception e) {
            return null;
        }
    }

    // ================================================================== 辅助

    private record Owner(ObjectNode harness, ObjectNode user) {}

    /** 以任务创建人的身份取数：他在空间里的角色、权限点、成员属性决定数据过滤 Harness 的规则 */
    private Owner owner(String spaceId, Long userId) {
        String role = "guest";
        Set<String> perms = authInterceptor.guestPerms(spaceId);
        ObjectNode user = Json.obj();
        SpaceMember mb = userId == null ? null : spaceService.member(spaceId, userId);
        if (mb != null) {
            role = mb.getRoleCode();
            perms = authInterceptor.loadPerms(spaceId, role);
        }
        User u = userId == null ? null : userMapper.selectById(userId);
        user.put("id", userId == null ? 0 : userId);
        user.put("username", u == null ? "system" : u.getUsername());
        user.put("display_name", u == null ? "定时任务" : u.getDisplayName());
        user.put("role", role);
        user.set("attrs", mb == null || mb.getAttrs() == null ? Json.obj() : mb.getAttrs());
        return new Owner(harnessService.payload(spaceId, userId, role, perms), user);
    }

    private ToolPlugin plugin(String spaceId, MetricDef m) {
        ToolPlugin p = null;
        if (m.getPluginId() != null) {
            try {
                p = mcpService.get(spaceId, m.getPluginId());
            } catch (BizException ignored) {
                // 指标绑定的数据源已删除，退回默认数据源
            }
        }
        if (p == null) p = mcpService.defaultServer(spaceId);
        BizException.check(p != null, "没有可用的数据源，请先在「数据源 · MCP」中配置");
        return p;
    }

    /** 「在 GET 中查看」按钮：只有 GET 有别人能访问的地址时才带（本机地址群里的人点不开），与问数回复的做法一致 */
    private String link(String path) {
        String base = channelService.publicBase();
        return base == null ? "" : base + path;
    }

    private static ObjectNode table(String title, List<ObjectNode> columns, ArrayNode rows) {
        ObjectNode t = Json.obj();
        t.put("title", title);
        ArrayNode cols = Json.arr();
        columns.forEach(cols::add);
        t.set("columns", cols);
        t.set("rows", rows);
        return t;
    }

    private static ObjectNode col(String key, String label, String type) {
        return Json.obj().put("key", key).put("label", label).put("type", type);
    }

    private static ObjectNode numCol(String key, String label, String unit, int precision) {
        return col(key, unit.isEmpty() ? label : label + "（" + unit + "）", "number").put("precision", precision);
    }

    /** 全是整数（单量、人数）就不显示小数，否则保留两位 */
    private static int prec(List<Double> values) {
        return values.stream().allMatch(v -> v == null || v == Math.rint(v)) ? 0 : 2;
    }

    private static ObjectNode tag(String text, String color) {
        return Json.obj().put("text", text).put("color", color);
    }

    private static ObjectNode chart(String type, String title, String unit, List<String> cats, List<ObjectNode> series) {
        ObjectNode c = Json.obj();
        c.put("type", type);
        c.put("title", title);
        c.put("unit", unit);
        c.set("categories", Json.arr(cats));
        ArrayNode ss = Json.arr();
        series.forEach(ss::add);
        c.set("series", ss);
        return c;
    }

    private static ObjectNode series(String name, List<Double> data) {
        ArrayNode a = Json.arr();
        for (Double v : data) {
            if (v == null) a.addNull();
            else a.add(round(v));
        }
        return Json.obj().put("name", name).set("data", a);
    }

    /** 各种日期写法统一成 yyyy-MM-dd：2026-11-30、2026-11-30 00:00:00、20261130 */
    static String day(String s) {
        if (s == null) return null;
        String x = s.trim();
        if (x.matches("^\\d{4}-\\d{2}-\\d{2}.*")) return x.substring(0, 10);
        if (x.matches("^\\d{8}$")) return x.substring(0, 4) + "-" + x.substring(4, 6) + "-" + x.substring(6, 8);
        return null;
    }

    private static String shortDay(String d) {
        return d.length() >= 10 ? d.substring(5, 10) : d;
    }

    private static Double num(JsonNode n) {
        if (n == null || n.isNull()) return null;
        if (n.isNumber()) return n.asDouble();
        try {
            return Double.parseDouble(n.asText().replace(",", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double pct(Double v, Double prev) {
        if (v == null || prev == null || prev == 0) return null;
        return (v - prev) / Math.abs(prev) * 100;
    }

    private static Double round(Double v) {
        return v == null ? null : Math.round(v * 100) / 100.0;
    }

    static String fmt(Double v) {
        if (v == null) return "—";
        if (v == Math.rint(v) && Math.abs(v) < 1e15) return String.format("%,d", v.longValue());
        return String.format("%,.2f", v);
    }

    private static String signed(Double pct) {
        return (pct > 0 ? "+" : "") + String.format("%.1f%%", pct);
    }

    private static String normName(String s) {
        return s == null ? "" : s.toLowerCase().replaceAll("[\\s_\\-·•（）()【】\\[\\]、，,。.:：/]+", "");
    }

    /** 摘要每行单独成段：飞书、企业微信、钉钉的 Markdown 对单个换行的处理不一样，空一行最稳 */
    private static String paragraphs(String s) {
        return s.trim().replaceAll("\n+", "\n\n");
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
