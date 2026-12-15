package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.MetricOpsEntities.MetricCleanupConfig;
import com.get.entity.MetricOpsEntities.MetricCleanupDomain;
import com.get.entity.MetricOpsEntities.MetricCleanupLog;
import com.get.entity.MetricOpsEntities.MetricRecycle;
import com.get.entity.MetricOpsEntities.MetricTask;
import com.get.entity.Space;
import com.get.entity.User;
import com.get.mapper.CoreMappers.SpaceMapper;
import com.get.mapper.CoreMappers.UserMapper;
import com.get.mapper.Mappers.MetricDefMapper;
import com.get.mapper.MetricOpsMappers.MetricCleanupConfigMapper;
import com.get.mapper.MetricOpsMappers.MetricCleanupDomainMapper;
import com.get.mapper.MetricOpsMappers.MetricCleanupLogMapper;
import com.get.mapper.MetricOpsMappers.MetricRecycleMapper;
import com.get.mapper.MetricOpsMappers.MetricTaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 低频指标自动清理：长期没人用的指标先标记「待清理」，宽限期满移进回收站，回收站保留期满彻底删除。
 * <ul>
 *   <li>「使用」：真人问数命中（网页、飞书等通道、对外 MCP；评测 / RSI 自动跑的不算）、试跑口径、定时任务取数、
 *       自动解析发现有人问到同口径。修改指标、点「还要用」也重新计时。最近活跃 = max(登记时间, 最近使用, 最近维护)。</li>
 *   <li>按指标域区分治理：每个指标域可以单独设闲置天数、宽限期、回收站保留天数（为空的项跟空间默认），也可以整个域不参与清理；
 *       没有指标域的指标归「未分域」（规则里 domain 存空串），同样可以单独设置。每天几点检查全空间统一。</li>
 *   <li>不清理：白名单里的指标（keep_forever，原「长期保留」；白名单指标也不进治理日报的待治理、自动解析不改它）、
 *       不参与清理的指标域里的指标、被启用中的阈值定时任务监控的指标、被其他指标依赖的指标。</li>
 *   <li>每天到点检查一次（默认 03:00），每个指标按自己指标域的规则：闲置满期的标记待清理（cleanup_at = 今天 + 宽限期）；
 *       标记后又有人使用 / 维护 / 加白名单 / 所在域不再参与的取消标记；到了 cleanup_at 仍然闲置的移进回收站（存下完整定义后删除指标，
 *       向量和物化视图随 MetricChangedEvent 一起清理）；回收站里过了保留期的彻底删除。</li>
 *   <li>恢复：按快照重新登记（编码被占用时换新编码），补回使用记录和白名单，引用它的定时任务改指向恢复后的指标。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MetricCleanupService {
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final MetricCleanupConfigMapper configMapper;
    private final MetricCleanupDomainMapper domainMapper;
    private final MetricRecycleMapper recycleMapper;
    private final MetricCleanupLogMapper logMapper;
    private final MetricDefMapper metricMapper;
    private final MetricTaskMapper taskMapper;
    private final SpaceMapper spaceMapper;
    private final UserMapper userMapper;
    private final MetricService metricService;
    private final JdbcTemplate jdbc;

    private final Set<String> running = ConcurrentHashMap.newKeySet();

    /** 一个指标实际生效的清理规则：指标域单独设置的项覆盖空间默认；own = 这个指标域有单独设置 */
    public record Policy(boolean enabled, int idleDays, int graceDays, int retentionDays, boolean own) {
        ObjectNode json() {
            return Json.obj().put("enabled", enabled).put("idleDays", idleDays).put("graceDays", graceDays)
                    .put("retentionDays", retentionDays).put("own", own);
        }
    }

    /** 指标域的键：没有指标域的指标归「未分域」，键是空串 */
    public static String domainKey(String d) {
        return d == null || d.isBlank() ? "" : d;
    }

    static String domainLabel(String key) {
        return key == null || key.isEmpty() ? "未分域" : key;
    }

    static String domainOff(String domain) {
        String k = domainKey(domain);
        return k.isEmpty() ? "未分域的指标不参与低频清理" : "指标域「" + k + "」不参与低频清理";
    }

    // ================================================================== 设置

    public MetricCleanupConfig config(String spaceId) {
        MetricCleanupConfig c = configMapper.selectById(spaceId);
        if (c == null) {
            c = new MetricCleanupConfig();
            c.setSpaceId(spaceId);
        }
        if (c.getEnabled() == null) c.setEnabled(true);
        if (c.getIdleDays() == null) c.setIdleDays(360);
        if (c.getGraceDays() == null) c.setGraceDays(30);
        if (c.getRetentionDays() == null) c.setRetentionDays(30);
        if (c.getRunTime() == null || !c.getRunTime().matches("([01]\\d|2[0-3]):[0-5]\\d")) c.setRunTime("03:00");
        return c;
    }

    public MetricCleanupConfig saveConfig(String spaceId, JsonNode b, Long userId) {
        boolean exists = configMapper.selectById(spaceId) != null;
        MetricCleanupConfig c = config(spaceId);
        if (b.has("enabled")) c.setEnabled(b.path("enabled").asBoolean(true));
        if (b.has("idleDays")) {
            int v = b.path("idleDays").asInt(360);
            BizException.check(v >= 30 && v <= 3650, "闲置天数要在 30～3650 天之间");
            c.setIdleDays(v);
        }
        if (b.has("graceDays")) {
            int v = b.path("graceDays").asInt(30);
            BizException.check(v >= 0 && v <= 180, "宽限期要在 0～180 天之间");
            c.setGraceDays(v);
        }
        if (b.has("retentionDays")) {
            int v = b.path("retentionDays").asInt(30);
            BizException.check(v >= 1 && v <= 365, "回收站保留天数要在 1～365 天之间");
            c.setRetentionDays(v);
        }
        if (b.has("runTime")) {
            String t = b.path("runTime").asText("03:00");
            BizException.check(t.matches("([01]\\d|2[0-3]):[0-5]\\d"), "检查时间的格式是 HH:mm");
            c.setRunTime(t);
        }
        c.setUpdatedBy(userId);
        if (exists) configMapper.updateById(c);
        else configMapper.insert(c);
        // 关掉时取消全部待清理标记；改了默认的闲置天数，已标记但不再满足条件的取消标记（新的标记留给每天的检查）
        recheckFlagged(spaceId, null, userId);
        return c;
    }

    // ------------------------------------------------------------------ 按指标域设置

    private Map<String, MetricCleanupDomain> rules(String spaceId) {
        Map<String, MetricCleanupDomain> out = new HashMap<>();
        for (MetricCleanupDomain r : domainMapper.selectList(new LambdaQueryWrapper<MetricCleanupDomain>().eq(MetricCleanupDomain::getSpaceId, spaceId))) {
            out.put(domainKey(r.getDomain()), r);
        }
        return out;
    }

    private MetricCleanupDomain rule(String spaceId, String key) {
        return rules(spaceId).get(domainKey(key));
    }

    static Policy policy(MetricCleanupConfig c, MetricCleanupDomain r) {
        if (r == null) return new Policy(true, c.getIdleDays(), c.getGraceDays(), c.getRetentionDays(), false);
        return new Policy(!Boolean.FALSE.equals(r.getEnabled()),
                r.getIdleDays() != null ? r.getIdleDays() : c.getIdleDays(),
                r.getGraceDays() != null ? r.getGraceDays() : c.getGraceDays(),
                r.getRetentionDays() != null ? r.getRetentionDays() : c.getRetentionDays(), true);
    }

    private Policy policyOf(MetricDef m) {
        return policy(config(m.getSpaceId()), rule(m.getSpaceId(), m.getDomain()));
    }

    /** 空间里出现过的指标域：指标上的、已有单独设置的、回收站里的（键，未分域是空串） */
    private Set<String> knownDomains(String spaceId) {
        Set<String> out = new LinkedHashSet<>(metricService.domains(spaceId));
        out.addAll(rules(spaceId).keySet());
        for (MetricRecycle r : recycleMapper.selectList(new LambdaQueryWrapper<MetricRecycle>().select(MetricRecycle::getDomain)
                .eq(MetricRecycle::getSpaceId, spaceId))) out.add(domainKey(r.getDomain()));
        return out;
    }

    /**
     * 按指标域单独设置：enabled=false 整个域不参与低频清理；idleDays / graceDays / retentionDays 为空的项跟空间默认。
     * 保存后，这个域里已标记、但按新规则不再满足条件的指标取消标记（新的标记留给每天的检查）。
     */
    public MetricCleanupDomain saveRule(String spaceId, JsonNode b, Long userId) {
        String key = domainKey(b.path("domain").asText(""));
        BizException.check(key.length() <= 64, "指标域名称太长");
        BizException.check(key.isEmpty() || knownDomains(spaceId).contains(key), "没有这个指标域：" + key);
        MetricCleanupDomain r = rule(spaceId, key);
        boolean exists = r != null;
        if (r == null) {
            r = new MetricCleanupDomain();
            r.setSpaceId(spaceId);
            r.setDomain(key);
        }
        r.setEnabled(!b.has("enabled") || b.path("enabled").asBoolean(true));
        r.setIdleDays(optDays(b, "idleDays", 30, 3650, "闲置天数要在 30～3650 天之间"));
        r.setGraceDays(optDays(b, "graceDays", 0, 180, "宽限期要在 0～180 天之间"));
        r.setRetentionDays(optDays(b, "retentionDays", 1, 365, "回收站保留天数要在 1～365 天之间"));
        r.setUpdatedBy(userId);
        if (exists) domainMapper.updateById(r);
        else domainMapper.insert(r);
        writeLog(spaceId, null, null, "指标域：" + domainLabel(key), "rule", ruleText(r, config(spaceId)), userId);
        recheckFlagged(spaceId, key, userId);
        return r;
    }

    /** 去掉某个指标域的单独设置，回到跟空间默认 */
    public void removeRule(String spaceId, String domain, Long userId) {
        String key = domainKey(domain);
        MetricCleanupDomain r = rule(spaceId, key);
        if (r == null) throw BizException.notFound("「" + domainLabel(key) + "」的单独设置");
        domainMapper.deleteById(r.getId());
        MetricCleanupConfig c = config(spaceId);
        writeLog(spaceId, null, null, "指标域：" + domainLabel(key), "rule",
                "恢复跟默认设置（闲置 " + c.getIdleDays() + " 天、宽限 " + c.getGraceDays() + " 天、回收站保留 " + c.getRetentionDays() + " 天）", userId);
        recheckFlagged(spaceId, key, userId);
    }

    private static String ruleText(MetricCleanupDomain r, MetricCleanupConfig c) {
        if (Boolean.FALSE.equals(r.getEnabled())) return "单独设置：这个指标域不参与低频清理，已标记的取消标记";
        List<String> parts = new ArrayList<>();
        parts.add(r.getIdleDays() == null ? "闲置天数跟默认（" + c.getIdleDays() + " 天）" : "闲置 " + r.getIdleDays() + " 天算低频");
        parts.add(r.getGraceDays() == null ? "宽限期跟默认（" + c.getGraceDays() + " 天）" : "宽限 " + r.getGraceDays() + " 天");
        parts.add(r.getRetentionDays() == null ? "回收站保留跟默认（" + c.getRetentionDays() + " 天）" : "回收站保留 " + r.getRetentionDays() + " 天");
        return "单独设置：" + String.join("、", parts);
    }

    private static Integer optDays(JsonNode b, String field, int min, int max, String msg) {
        JsonNode v = b.path(field);
        if (v.isMissingNode() || v.isNull() || (v.isTextual() && v.asText().isBlank())) return null;
        BizException.check(v.isIntegralNumber() || v.asText().trim().matches("\\d+"), msg);
        int n = v.isIntegralNumber() ? v.asInt() : Integer.parseInt(v.asText().trim());
        BizException.check(n >= min && n <= max, msg);
        return n;
    }

    /** 某个指标域（null = 全部）里已标记的指标按现在的规则重新看一遍：不再满足条件的取消标记 */
    private void recheckFlagged(String spaceId, String key, Long userId) {
        MetricCleanupConfig c = config(spaceId);
        Map<String, MetricCleanupDomain> rules = rules(spaceId);
        LocalDate today = LocalDate.now();
        for (MetricDef m : flaggedMetrics(spaceId)) {
            String k = domainKey(m.getDomain());
            if (key != null && !key.equals(k)) continue;
            Policy p = policy(c, rules.get(k));
            if (!Boolean.TRUE.equals(c.getEnabled())) unflag(m, "关闭了低频清理", userId);
            else if (!p.enabled()) unflag(m, domainOff(m.getDomain()), userId);
            else if (idleDays(m, today) < p.idleDays()) unflag(m, "闲置天数改成了 " + p.idleDays() + " 天，不再满足条件", userId);
        }
    }

    // ================================================================== 计算

    /** 最近活跃时间 = max(登记时间, 最近使用, 最近维护) */
    static LocalDateTime activeAt(MetricDef m) {
        LocalDateTime t = m.getCreatedAt();
        for (LocalDateTime x : new LocalDateTime[]{m.getLastUsedAt(), m.getLastMaintainedAt()}) {
            if (x != null && (t == null || x.isAfter(t))) t = x;
        }
        return t;
    }

    static long idleDays(MetricDef m, LocalDate today) {
        LocalDateTime t = activeAt(m);
        return t == null ? 0 : Math.max(0, ChronoUnit.DAYS.between(t.toLocalDate(), today));
    }

    /**
     * 不参与清理的指标 → [类型, 原因]。类型：whitelist 在白名单里、domain 所在指标域不参与、
     * task 被启用中的阈值定时任务监控、lineage 被其他指标依赖（血缘下游还在）。
     */
    private Map<Long, String[]> exemptions(String spaceId, List<MetricDef> metrics, Map<String, MetricCleanupDomain> rules) {
        Map<Long, String[]> out = new HashMap<>();
        for (MetricDef m : metrics) {
            if (Boolean.TRUE.equals(m.getKeepForever())) {
                String why = m.getWhitelistReason();
                out.put(m.getId(), new String[]{"whitelist", "在白名单里" + (why == null || why.isBlank() ? "" : "（" + why + "）")});
                continue;
            }
            MetricCleanupDomain r = rules.get(domainKey(m.getDomain()));
            if (r != null && Boolean.FALSE.equals(r.getEnabled())) out.put(m.getId(), new String[]{"domain", domainOff(m.getDomain())});
        }
        for (MetricTask t : taskMapper.selectList(new LambdaQueryWrapper<MetricTask>().eq(MetricTask::getSpaceId, spaceId)
                .eq(MetricTask::getEnabled, true).isNotNull(MetricTask::getMetricId))) {
            out.putIfAbsent(t.getMetricId(), new String[]{"task", "定时任务「" + t.getName() + "」在监控它"});
        }
        // 派生指标基于它、复合指标用到它：清掉会让下游指标的口径断掉
        for (MetricDef d : metricMapper.selectList(new LambdaQueryWrapper<MetricDef>()
                .select(MetricDef::getId, MetricDef::getName, MetricDef::getDependsOn)
                .eq(MetricDef::getSpaceId, spaceId).isNotNull(MetricDef::getDependsOn))) {
            if (d.getDependsOn() == null || !d.getDependsOn().isArray()) continue;
            for (JsonNode x : d.getDependsOn()) {
                if (x.asLong(0) > 0) out.putIfAbsent(x.asLong(), new String[]{"lineage", "被指标「" + d.getName() + "」依赖"});
            }
        }
        return out;
    }

    private List<MetricDef> flaggedMetrics(String spaceId) {
        return metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId).isNotNull(MetricDef::getCleanupAt));
    }

    private static List<MetricDef> inScope(List<MetricDef> all, String scope) {
        return scope == null ? all : all.stream().filter(m -> scope.equals(domainKey(m.getDomain()))).toList();
    }

    // ================================================================== 检查（每天定时 / 手动）

    @Scheduled(initialDelay = 120_000, fixedDelay = 60_000)
    public void tick() {
        try {
            LocalDateTime now = LocalDateTime.now();
            LocalDate today = now.toLocalDate();
            for (Space s : spaceMapper.selectList(new LambdaQueryWrapper<Space>().select(Space::getId))) {
                MetricCleanupConfig c = config(s.getId());
                if (!Boolean.TRUE.equals(c.getEnabled())) continue;
                if (c.getLastRunDate() != null && !c.getLastRunDate().isBefore(today)) continue;
                if (now.toLocalTime().isBefore(LocalTime.parse(c.getRunTime()))) continue;
                // 先记下今天跑过：失败了也不会每分钟重试（界面上可以手动执行）
                c.setLastRunDate(today);
                if (configMapper.selectById(s.getId()) == null) configMapper.insert(c);
                else configMapper.updateById(c);
                try {
                    run(s.getId(), "schedule", false, null, null);
                } catch (Exception e) {
                    log.warn("metric cleanup for space {} failed: {}", s.getId(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("metric cleanup tick failed: {}", e.getMessage());
        }
    }

    /**
     * 检查一次。dryRun=true 只返回会发生什么（预览），不改任何东西；scope 不为空时只检查这个指标域（空串 = 未分域）。
     * 每个指标按自己指标域的规则（闲置天数、宽限期、回收站保留天数）。
     * 返回 {dryRun, scope, stats:{total, idle, exempt, flagged, unflagged, recycled, purged}, flag[], unflag[], recycle[], purge[]}
     */
    public ObjectNode run(String spaceId, String trigger, boolean dryRun, Long operatorId, String scope) {
        if (!dryRun && !running.add(spaceId)) throw new BizException("正在检查，请稍后再试");
        try {
            MetricCleanupConfig c = config(spaceId);
            LocalDate today = LocalDate.now();
            List<MetricDef> all = metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId));
            Map<String, MetricCleanupDomain> rules = rules(spaceId);
            Map<Long, String[]> exempt = exemptions(spaceId, all, rules);
            List<MetricDef> metrics = inScope(all, scope);
            ArrayNode flag = Json.arr(), unflag = Json.arr(), recycle = Json.arr(), purge = Json.arr();
            int idleCount = 0, exemptCount = 0;
            for (MetricDef m : metrics) {
                Policy p = policy(c, rules.get(domainKey(m.getDomain())));
                long idle = idleDays(m, today);
                boolean over = idle >= p.idleDays();
                if (over) idleCount++;
                String[] why = exempt.get(m.getId());
                if (why != null) exemptCount++;
                if (why != null || !over) {
                    if (m.getCleanupAt() != null) {
                        String reason = why != null ? why[1] : reasonOfActivity(m);
                        unflag.add(item(m, idle, today, p, why).put("reason", reason));
                        if (!dryRun) unflag(m, reason, operatorId);
                    }
                    continue;
                }
                if (m.getCleanupAt() == null) {
                    LocalDate at = today.plusDays(p.graceDays());
                    if (p.graceDays() == 0) {
                        recycle.add(item(m, idle, today, p, null).put("reason", "闲置 " + idle + " 天（宽限期为 0，直接移进回收站）"));
                        if (!dryRun) recycle(m, idle, "闲置 " + idle + " 天", operatorId, p.retentionDays());
                    } else {
                        flag.add(item(m, idle, today, p, null).put("cleanupAt", at.toString()));
                        if (!dryRun) flag(m, at, idle, operatorId);
                    }
                } else if (!today.isBefore(m.getCleanupAt())) {
                    recycle.add(item(m, idle, today, p, null).put("reason", "闲置 " + idle + " 天，宽限期内也没人使用"));
                    if (!dryRun) recycle(m, idle, "闲置 " + idle + " 天，宽限期内也没人使用", operatorId, p.retentionDays());
                }
            }
            for (MetricRecycle r : recycleMapper.selectList(new LambdaQueryWrapper<MetricRecycle>().eq(MetricRecycle::getSpaceId, spaceId)
                    .le(MetricRecycle::getPurgeAt, today))) {
                if (scope != null && !scope.equals(domainKey(r.getDomain()))) continue;
                purge.add(Json.obj().put("id", r.getId()).put("code", r.getCode()).put("name", r.getName()).put("domain", r.getDomain())
                        .put("deletedAt", r.getDeletedAt() == null ? null : r.getDeletedAt().format(TS)));
                if (!dryRun) purge(r, "回收站保留期已满，彻底删除", operatorId);
            }
            ObjectNode stats = Json.obj().put("total", metrics.size()).put("idle", idleCount).put("exempt", exemptCount)
                    .put("flagged", flag.size()).put("unflagged", unflag.size()).put("recycled", recycle.size()).put("purged", purge.size());
            if (!dryRun) {
                MetricCleanupConfig cur = config(spaceId);
                cur.setLastRunAt(LocalDateTime.now());
                // 只检查了一个指标域时不算今天检查过：其他域还要等每天的定时检查
                if (scope == null) cur.setLastRunDate(today);
                ObjectNode last = stats.deepCopy().put("trigger", trigger);
                if (scope != null) last.put("domain", domainLabel(scope));
                cur.setLastStats(last);
                if (configMapper.selectById(spaceId) == null) configMapper.insert(cur);
                else configMapper.updateById(cur);
                if (flag.size() + unflag.size() + recycle.size() + purge.size() > 0) {
                    log.info("metric cleanup {} ({}{}): {}", spaceId, trigger, scope == null ? "" : ", domain " + domainLabel(scope), stats);
                }
            }
            ObjectNode out = Json.obj();
            out.put("dryRun", dryRun);
            out.put("scope", scope);
            out.set("stats", stats);
            out.set("flag", flag);
            out.set("unflag", unflag);
            out.set("recycle", recycle);
            out.set("purge", purge);
            return out;
        } finally {
            if (!dryRun) running.remove(spaceId);
        }
    }

    private static String reasonOfActivity(MetricDef m) {
        LocalDateTime used = m.getLastUsedAt(), kept = m.getLastMaintainedAt();
        if (kept != null && (used == null || kept.isAfter(used))) return "有人维护过（修改指标或确认还要用）";
        return "又有人使用了（问数 / 试跑 / 定时任务）";
    }

    private ObjectNode item(MetricDef m, long idle, LocalDate today, Policy p, String[] exempt) {
        ObjectNode o = Json.obj();
        o.put("id", m.getId());
        o.put("code", m.getCode());
        o.put("name", m.getName());
        o.put("domain", m.getDomain());
        o.put("status", m.getStatus());
        o.put("useCount", m.getUseCount() == null ? 0 : m.getUseCount());
        LocalDateTime act = activeAt(m);
        o.put("activeAt", act == null ? null : act.format(TS));
        o.put("lastUsedAt", m.getLastUsedAt() == null ? null : m.getLastUsedAt().format(TS));
        o.put("lastMaintainedAt", m.getLastMaintainedAt() == null ? null : m.getLastMaintainedAt().format(TS));
        o.put("createdAt", m.getCreatedAt() == null ? null : m.getCreatedAt().format(TS));
        o.put("idleDays", idle);
        boolean wl = Boolean.TRUE.equals(m.getKeepForever());
        o.put("whitelisted", wl);
        o.put("keepForever", wl);
        if (wl) {
            o.put("whitelistReason", m.getWhitelistReason());
            o.put("whitelistedBy", m.getWhitelistedBy());
            o.put("whitelistedAt", m.getWhitelistedAt() == null ? null : m.getWhitelistedAt().format(TS));
        }
        // 按这个指标所在指标域的规则
        o.put("idleLimit", p.idleDays());
        o.put("graceDays", p.graceDays());
        o.put("ownRule", p.own());
        o.put("daysToFlag", Math.max(0, p.idleDays() - idle));
        if (exempt != null) {
            o.put("exemptKind", exempt[0]);
            o.put("exemptReason", exempt[1]);
        }
        if (m.getCleanupAt() != null) {
            o.put("cleanupAt", m.getCleanupAt().toString());
            o.put("daysLeft", Math.max(0, ChronoUnit.DAYS.between(today, m.getCleanupAt())));
        }
        return o;
    }

    // ================================================================== 单个指标的动作

    private void flag(MetricDef m, LocalDate at, long idle, Long operatorId) {
        metricMapper.update(null, new LambdaUpdateWrapper<MetricDef>().eq(MetricDef::getId, m.getId())
                .set(MetricDef::getCleanupAt, at).setSql("updated_at = updated_at"));
        m.setCleanupAt(at);
        writeLog(m.getSpaceId(), m.getId(), m.getCode(), m.getName(), "flagged", "闲置 " + idle + " 天，" + at + " 移进回收站", operatorId);
    }

    private void unflag(MetricDef m, String reason, Long operatorId) {
        metricMapper.update(null, new LambdaUpdateWrapper<MetricDef>().eq(MetricDef::getId, m.getId())
                .set(MetricDef::getCleanupAt, null).setSql("updated_at = updated_at"));
        m.setCleanupAt(null);
        writeLog(m.getSpaceId(), m.getId(), m.getCode(), m.getName(), "unflagged", "取消待清理：" + reason, operatorId);
    }

    /** 移进回收站：存下完整定义，再走指标删除（向量、物化视图随事件清理） */
    private MetricRecycle recycle(MetricDef m, long idle, String reason, Long operatorId, int retentionDays) {
        LocalDate purgeAt = LocalDate.now().plusDays(retentionDays);
        MetricRecycle r = new MetricRecycle();
        r.setSpaceId(m.getSpaceId());
        r.setMetricId(m.getId());
        r.setCode(m.getCode());
        r.setName(m.getName());
        r.setDomain(m.getDomain());
        r.setSnapshot(Json.tree(m));
        r.setReason(reason);
        r.setIdleDays((int) Math.min(idle, Integer.MAX_VALUE));
        r.setLastActiveAt(activeAt(m));
        r.setDeletedBy(operatorId);
        r.setDeletedAt(LocalDateTime.now());
        r.setPurgeAt(purgeAt);
        recycleMapper.insert(r);
        metricService.delete(m);
        writeLog(m.getSpaceId(), m.getId(), m.getCode(), m.getName(), "recycled", reason + "；回收站保留到 " + purgeAt + "，到期彻底删除", operatorId);
        return r;
    }

    private void purge(MetricRecycle r, String reason, Long operatorId) {
        recycleMapper.deleteById(r.getId());
        writeLog(r.getSpaceId(), r.getMetricId(), r.getCode(), r.getName(), "purged", reason, operatorId);
    }

    /** 还要用：重新计时，取消待清理标记 */
    public void keepUsing(String spaceId, Long metricId, Long operatorId) {
        MetricDef m = metric(spaceId, metricId);
        metricMapper.update(null, new LambdaUpdateWrapper<MetricDef>().eq(MetricDef::getId, metricId)
                .set(MetricDef::getLastMaintainedAt, LocalDateTime.now()).set(MetricDef::getCleanupAt, null).setSql("updated_at = updated_at"));
        writeLog(spaceId, metricId, m.getCode(), m.getName(), "kept", "确认还要用，重新计时" + (m.getCleanupAt() != null ? "，取消待清理" : ""), operatorId);
    }

    // ------------------------------------------------------------------ 指标白名单

    /**
     * 加入白名单：白名单里的指标不参与低频清理（不标记、不移进回收站、不能手动清理），治理日报的「待治理」不列它，自动解析也不改它。
     * 已在白名单里的跳过。返回 {added, skipped}
     */
    public ObjectNode whitelistAdd(String spaceId, List<Long> ids, String reason, Long operatorId) {
        List<Long> want = ids == null ? List.of() : ids.stream().filter(Objects::nonNull).distinct().toList();
        BizException.check(!want.isEmpty(), "请选择要加入白名单的指标");
        BizException.check(want.size() <= 200, "一次最多加 200 个指标");
        String why = reason == null || reason.isBlank() ? null : reason.trim();
        if (why != null && why.length() > 200) why = why.substring(0, 200);
        List<MetricDef> list = new ArrayList<>();
        for (Long id : want) list.add(metric(spaceId, id));
        LocalDateTime now = LocalDateTime.now();
        int added = 0;
        for (MetricDef m : list) {
            if (Boolean.TRUE.equals(m.getKeepForever())) continue;
            metricMapper.update(null, new LambdaUpdateWrapper<MetricDef>().eq(MetricDef::getId, m.getId())
                    .set(MetricDef::getKeepForever, true).set(MetricDef::getWhitelistReason, why)
                    .set(MetricDef::getWhitelistedBy, operatorId).set(MetricDef::getWhitelistedAt, now)
                    .set(MetricDef::getCleanupAt, null).setSql("updated_at = updated_at"));
            writeLog(spaceId, m.getId(), m.getCode(), m.getName(), "pinned", "加入白名单" + (why == null ? "" : "：" + why)
                    + "，不参与低频清理和指标治理" + (m.getCleanupAt() != null ? "，取消待清理" : ""), operatorId);
            added++;
        }
        return Json.obj().put("added", added).put("skipped", want.size() - added);
    }

    /** 移出白名单：重新参与低频清理和指标治理（闲置早已满期的，下次检查标记待清理，还有宽限期） */
    public void whitelistRemove(String spaceId, Long metricId, Long operatorId) {
        MetricDef m = metric(spaceId, metricId);
        BizException.check(Boolean.TRUE.equals(m.getKeepForever()), "「" + m.getName() + "」不在白名单里");
        metricMapper.update(null, new LambdaUpdateWrapper<MetricDef>().eq(MetricDef::getId, metricId)
                .set(MetricDef::getKeepForever, false).set(MetricDef::getWhitelistReason, null)
                .set(MetricDef::getWhitelistedBy, null).set(MetricDef::getWhitelistedAt, null).setSql("updated_at = updated_at"));
        writeLog(spaceId, metricId, m.getCode(), m.getName(), "unpinned", "移出白名单，重新参与低频清理和指标治理", operatorId);
    }

    /** 旧接口「长期保留 / 取消」：就是加入 / 移出白名单 */
    public void pin(String spaceId, Long metricId, boolean on, String reason, Long operatorId) {
        if (on) whitelistAdd(spaceId, List.of(metricId), reason, operatorId);
        else if (Boolean.TRUE.equals(metric(spaceId, metricId).getKeepForever())) whitelistRemove(spaceId, metricId, operatorId);
    }

    /** 立即移进回收站（手动）：白名单、所在指标域不参与、被定时任务监控、被其他指标依赖的不行 */
    public MetricRecycle recycleNow(String spaceId, Long metricId, Long operatorId) {
        MetricDef m = metric(spaceId, metricId);
        BizException.check(!Boolean.TRUE.equals(m.getKeepForever()), "「" + m.getName() + "」在白名单里，先移出白名单再清理");
        String[] why = exemptions(spaceId, List.of(m), rules(spaceId)).get(metricId);
        if (why != null) {
            String next = switch (why[0]) {
                case "domain" -> "，要清理先在「低频清理」里让这个指标域参与清理";
                case "task" -> "，先停用或删除那个任务再清理";
                case "lineage" -> "，先调整依赖它的指标再清理";
                default -> "";
            };
            throw new BizException(why[1] + next);
        }
        return recycle(m, idleDays(m, LocalDate.now()), "手动移进回收站", operatorId, policyOf(m).retentionDays());
    }

    /** 从回收站恢复：按快照重新登记，补回使用记录和白名单，引用它的定时任务改指向恢复后的指标 */
    public MetricDef restore(String spaceId, Long recycleId, Long operatorId) {
        MetricRecycle r = recycleRow(spaceId, recycleId);
        ObjectNode snap = r.getSnapshot() != null && r.getSnapshot().isObject() ? ((ObjectNode) r.getSnapshot()).deepCopy() : Json.obj();
        LocalDateTime lastUsed = parseTime(snap.path("lastUsedAt").asText(null));
        int useCount = snap.path("useCount").asInt(0);
        boolean keep = snap.path("keepForever").asBoolean(false);
        String wlReason = snap.hasNonNull("whitelistReason") ? snap.get("whitelistReason").asText() : null;
        Long wlBy = snap.hasNonNull("whitelistedBy") ? snap.get("whitelistedBy").asLong() : null;
        LocalDateTime wlAt = parseTime(snap.path("whitelistedAt").asText(null));
        Long createdBy = snap.hasNonNull("createdBy") ? snap.get("createdBy").asLong() : null;
        // 时间字段的格式（yyyy-MM-dd HH:mm:ss）不是反序列化认的 ISO 格式，这里统一去掉，由下面单独补回
        for (String k : List.of("id", "createdAt", "updatedAt", "lastUsedAt", "lastMaintainedAt", "cleanupAt", "indexStatus", "useCount",
                "whitelistedAt")) snap.remove(k);
        MetricDef d = Json.convert(snap, MetricDef.class);
        d.setId(null);
        d.setSpaceId(spaceId);
        String note = "";
        if (d.getCode() != null && metricService.byCode(spaceId, d.getCode()) != null) {
            note = "；原编码 " + d.getCode() + " 已被占用，换了新编码";
            d.setCode(null);
        }
        MetricDef saved = metricService.save(spaceId, d, operatorId);
        LambdaUpdateWrapper<MetricDef> w = new LambdaUpdateWrapper<MetricDef>().eq(MetricDef::getId, saved.getId())
                .set(MetricDef::getUseCount, useCount).set(MetricDef::getLastMaintainedAt, LocalDateTime.now())
                .set(MetricDef::getKeepForever, keep).setSql("updated_at = updated_at");
        if (keep) {
            w.set(MetricDef::getWhitelistReason, wlReason).set(MetricDef::getWhitelistedBy, wlBy)
                    .set(MetricDef::getWhitelistedAt, wlAt != null ? wlAt : LocalDateTime.now());
        }
        if (lastUsed != null) w.set(MetricDef::getLastUsedAt, lastUsed);
        if (createdBy != null) w.set(MetricDef::getCreatedBy, createdBy);
        metricMapper.update(null, w);
        int relinked = jdbc.update("UPDATE metric_task SET metric_id = ? WHERE space_id = ? AND metric_id = ?", saved.getId(), spaceId, r.getMetricId());
        recycleMapper.deleteById(r.getId());
        writeLog(spaceId, saved.getId(), saved.getCode(), saved.getName(), "restored",
                "从回收站恢复" + note + (relinked > 0 ? "；" + relinked + " 个定时任务改指向恢复后的指标" : ""), operatorId);
        return metricMapper.selectById(saved.getId());
    }

    /** 从回收站彻底删除（手动） */
    public void purgeNow(String spaceId, Long recycleId, Long operatorId) {
        purge(recycleRow(spaceId, recycleId), "手动从回收站彻底删除", operatorId);
    }

    // ================================================================== 事件：指标被修改 → 重新计时

    /** 指标被修改（MetricService.save 记了最近维护时间，也可能换了指标域）或被使用后，已标记的按现在的规则看要不要取消标记 */
    @EventListener
    public void onMetricChanged(MetricChangedEvent e) {
        if (e.deleted()) return;
        try {
            MetricDef m = metricMapper.selectById(e.metricId());
            if (m == null || m.getCleanupAt() == null) return;
            Policy p = policyOf(m);
            if (Boolean.TRUE.equals(m.getKeepForever())) unflag(m, "加入了白名单", null);
            else if (!p.enabled()) unflag(m, domainOff(m.getDomain()), null);
            else if (idleDays(m, LocalDate.now()) < p.idleDays()) unflag(m, reasonOfActivity(m), null);
        } catch (Exception ex) {
            log.warn("metric cleanup unflag of {} failed: {}", e.metricId(), ex.getMessage());
        }
    }

    // ================================================================== 历史回填

    /** 启动时用问数记录回填最近使用时间（只看真人提问；已有更晚的时间不动） */
    @EventListener(ApplicationReadyEvent.class)
    public void backfill() {
        try {
            String sources = String.join(",", MetricService.PEOPLE_SOURCES.stream().map(s -> "'" + s + "'").sorted().toList());
            int n = jdbc.update("UPDATE metric_def m JOIN (SELECT t.space_id, j.code, MAX(t.created_at) AS last_at FROM chat_turn t "
                    + "JOIN chat_session s ON s.id = t.session_id "
                    + "JOIN JSON_TABLE(t.metric_codes, '$[*]' COLUMNS (code VARCHAR(64) PATH '$')) j "
                    + "WHERE t.metric_codes IS NOT NULL AND s.source IN (" + sources + ") GROUP BY t.space_id, j.code) u "
                    + "ON u.space_id = m.space_id AND u.code = m.code "
                    + "SET m.last_used_at = u.last_at, m.updated_at = m.updated_at "
                    + "WHERE m.last_used_at IS NULL OR m.last_used_at < u.last_at");
            if (n > 0) log.info("metric cleanup: backfilled last_used_at of {} metrics from chat history", n);
        } catch (Exception e) {
            log.warn("metric cleanup backfill failed: {}", e.getMessage());
        }
    }

    // ================================================================== 概览

    /**
     * 设置、统计、待清理、闲置排行、白名单、回收站、清理记录。scope 不为空时统计和列表只看这个指标域（空串 = 未分域），
     * 清理记录和 domains（每个指标域的汇总和规则）不受影响。
     */
    public ObjectNode overview(String spaceId, String scope) {
        MetricCleanupConfig c = config(spaceId);
        LocalDate today = LocalDate.now();
        List<MetricDef> all = metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId));
        Map<String, MetricCleanupDomain> rules = rules(spaceId);
        Map<Long, String[]> exempt = exemptions(spaceId, all, rules);
        List<MetricRecycle> binAll = recycleMapper.selectList(new LambdaQueryWrapper<MetricRecycle>().eq(MetricRecycle::getSpaceId, spaceId)
                .orderByDesc(MetricRecycle::getDeletedAt));

        // 每个指标域的汇总（不受 scope 影响）：未分域排最后
        Map<String, ObjectNode> doms = new TreeMap<>(Comparator.comparing(String::isEmpty).thenComparing(Comparator.naturalOrder()));
        for (MetricDef m : all) {
            String k = domainKey(m.getDomain());
            ObjectNode d = doms.computeIfAbsent(k, MetricCleanupService::domainRow);
            Policy p = policy(c, rules.get(k));
            inc(d, "metrics");
            if (idleDays(m, today) >= p.idleDays()) inc(d, "idle");
            if (m.getCleanupAt() != null) inc(d, "flagged");
            if (Boolean.TRUE.equals(m.getKeepForever())) inc(d, "whitelisted");
            if (exempt.containsKey(m.getId())) inc(d, "exempt");
        }
        for (String k : rules.keySet()) doms.computeIfAbsent(k, MetricCleanupService::domainRow);
        for (MetricRecycle r : binAll) inc(doms.computeIfAbsent(domainKey(r.getDomain()), MetricCleanupService::domainRow), "recycle");
        ArrayNode da = Json.arr();
        doms.forEach((k, d) -> {
            MetricCleanupDomain r = rules.get(k);
            d.set("policy", policy(c, r).json());
            d.set("rule", r == null ? null : Json.obj().put("enabled", !Boolean.FALSE.equals(r.getEnabled()))
                    .put("idleDays", r.getIdleDays()).put("graceDays", r.getGraceDays()).put("retentionDays", r.getRetentionDays())
                    .put("updatedAt", r.getUpdatedAt() == null ? null : r.getUpdatedAt().format(TS)));
            da.add(d);
        });

        // 当前范围
        List<MetricDef> metrics = inScope(all, scope);
        List<ObjectNode> flagged = new ArrayList<>(), idle = new ArrayList<>(), white = new ArrayList<>();
        int overCount = 0, never = 0, exemptCount = 0;
        for (MetricDef m : metrics) {
            Policy p = policy(c, rules.get(domainKey(m.getDomain())));
            long d = idleDays(m, today);
            if (d >= p.idleDays()) overCount++;
            if (m.getLastUsedAt() == null) never++;
            String[] why = exempt.get(m.getId());
            if (why != null) exemptCount++;
            ObjectNode o = item(m, d, today, p, why);
            if (m.getCleanupAt() != null) flagged.add(o);
            else idle.add(o);
            if (Boolean.TRUE.equals(m.getKeepForever())) white.add(o);
        }
        flagged.sort(Comparator.comparing(o -> o.path("cleanupAt").asText("")));
        idle.sort(Comparator.comparingLong((ObjectNode o) -> o.path("idleDays").asLong()).reversed());
        white.sort(Comparator.comparing((ObjectNode o) -> o.path("whitelistedAt").asText("")).reversed());
        List<MetricRecycle> bin = scope == null ? binAll : binAll.stream().filter(r -> scope.equals(domainKey(r.getDomain()))).toList();
        List<MetricCleanupLog> logs = logMapper.selectList(new LambdaQueryWrapper<MetricCleanupLog>().eq(MetricCleanupLog::getSpaceId, spaceId)
                .orderByDesc(MetricCleanupLog::getId).last("limit 50"));

        ObjectNode out = Json.obj();
        out.set("config", Json.tree(c));
        out.put("scope", scope);
        out.set("scopePolicy", scope == null ? null : policy(c, rules.get(scope)).json());
        LocalDateTime next = LocalDateTime.of(today, LocalTime.parse(c.getRunTime()));
        if ((c.getLastRunDate() != null && !c.getLastRunDate().isBefore(today)) || next.isBefore(LocalDateTime.now())) next = next.plusDays(1);
        out.put("nextRunAt", Boolean.TRUE.equals(c.getEnabled()) ? next.format(TS) : null);
        out.set("stats", Json.obj().put("total", metrics.size()).put("idle", overCount).put("flagged", flagged.size())
                .put("pinned", white.size()).put("whitelisted", white.size()).put("exempt", exemptCount).put("neverUsed", never).put("recycle", bin.size()));
        out.set("domains", da);
        ArrayNode fa = Json.arr();
        flagged.forEach(fa::add);
        out.set("flagged", fa);
        ArrayNode ia = Json.arr();
        idle.stream().limit(50).forEach(ia::add);
        out.set("idle", ia);
        Map<Long, String> adders = userNames(white.stream().map(o -> o.hasNonNull("whitelistedBy") ? o.get("whitelistedBy").asLong() : null).toList());
        ArrayNode wa = Json.arr();
        for (ObjectNode o : white) {
            if (o.hasNonNull("whitelistedBy")) o.put("whitelistedByName", adders.get(o.get("whitelistedBy").asLong()));
            wa.add(o);
        }
        out.set("whitelist", wa);
        ArrayNode ba = Json.arr();
        for (MetricRecycle r : bin) {
            ObjectNode o = Json.obj();
            o.put("id", r.getId());
            o.put("metricId", r.getMetricId());
            o.put("code", r.getCode());
            o.put("name", r.getName());
            o.put("domain", r.getDomain());
            o.put("reason", r.getReason());
            o.put("idleDays", r.getIdleDays());
            o.put("lastActiveAt", r.getLastActiveAt() == null ? null : r.getLastActiveAt().format(TS));
            o.put("deletedBy", r.getDeletedBy());
            o.put("deletedAt", r.getDeletedAt() == null ? null : r.getDeletedAt().format(TS));
            o.put("purgeAt", r.getPurgeAt() == null ? null : r.getPurgeAt().toString());
            o.put("daysLeft", r.getPurgeAt() == null ? 0 : Math.max(0, ChronoUnit.DAYS.between(today, r.getPurgeAt())));
            JsonNode s = r.getSnapshot();
            o.put("caliber", s == null ? null : s.path("caliber").asText(null));
            o.put("caliberSql", s == null ? null : s.path("caliberSql").asText(null));
            ba.add(o);
        }
        out.set("recycle", ba);
        Map<Long, String> names = userNames(logs.stream().map(MetricCleanupLog::getOperatorId).toList());
        ArrayNode la = Json.arr();
        for (MetricCleanupLog l : logs) {
            ObjectNode o = (ObjectNode) Json.tree(l);
            o.put("operatorName", l.getOperatorId() == null ? null : names.get(l.getOperatorId()));
            la.add(o);
        }
        out.set("logs", la);
        Map<Long, String> deleters = userNames(bin.stream().map(MetricRecycle::getDeletedBy).toList());
        for (JsonNode o : ba) {
            if (o.hasNonNull("deletedBy")) ((ObjectNode) o).put("deletedByName", deleters.get(o.get("deletedBy").asLong()));
        }
        return out;
    }

    private static ObjectNode domainRow(String key) {
        return Json.obj().put("domain", key).put("label", domainLabel(key)).put("metrics", 0).put("idle", 0).put("flagged", 0)
                .put("whitelisted", 0).put("exempt", 0).put("recycle", 0);
    }

    private static void inc(ObjectNode o, String field) {
        o.put(field, o.path(field).asInt(0) + 1);
    }

    // ================================================================== 工具

    private void writeLog(String spaceId, Long metricId, String code, String name, String action, String detail, Long operatorId) {
        try {
            MetricCleanupLog l = new MetricCleanupLog();
            l.setSpaceId(spaceId);
            l.setMetricId(metricId);
            l.setCode(code);
            l.setName(name == null ? null : name.length() > 120 ? name.substring(0, 120) : name);
            l.setAction(action);
            l.setDetail(detail == null ? null : detail.length() > 500 ? detail.substring(0, 500) : detail);
            l.setOperatorId(operatorId);
            l.setCreatedAt(LocalDateTime.now());
            logMapper.insert(l);
        } catch (Exception e) {
            log.warn("write metric cleanup log failed: {}", e.getMessage());
        }
    }

    private Map<Long, String> userNames(List<Long> ids) {
        Map<Long, String> out = new HashMap<>();
        List<Long> want = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (want.isEmpty()) return out;
        for (User u : userMapper.selectBatchIds(want)) {
            out.put(u.getId(), u.getDisplayName() != null && !u.getDisplayName().isBlank() ? u.getDisplayName() : u.getUsername());
        }
        return out;
    }

    private MetricDef metric(String spaceId, Long id) {
        MetricDef m = id == null ? null : metricMapper.selectById(id);
        if (m == null || !m.getSpaceId().equals(spaceId)) throw BizException.notFound("指标");
        return m;
    }

    private MetricRecycle recycleRow(String spaceId, Long id) {
        MetricRecycle r = id == null ? null : recycleMapper.selectById(id);
        if (r == null || !r.getSpaceId().equals(spaceId)) throw BizException.notFound("回收站里的指标");
        return r;
    }

    private static LocalDateTime parseTime(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return LocalDateTime.parse(s, TS);
        } catch (Exception e) {
            try {
                return LocalDateTime.parse(s);
            } catch (Exception e2) {
                return null;
            }
        }
    }
}
