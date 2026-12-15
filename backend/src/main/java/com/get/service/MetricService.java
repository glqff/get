package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.MetricOpsEntities.MetricAutoConfig;
import com.get.mapper.Mappers.MetricDefMapper;
import com.get.mapper.MetricOpsMappers.MetricAutoConfigMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/** 指标元数据：登记 / 编辑 / 自动编码 / 向量化。问数时缺失的指标由 AI 生成后经 registerDraft 落库。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MetricService {
    private static final Set<String> TYPES = Set.of("atomic", "derived", "composite");
    private static final Set<String> PERIODS = Set.of("day", "week", "month", "quarter", "year", "realtime");
    private static final Set<String> LEVELS = Set.of("L1", "L2", "L3", "L4");
    /** 真人提问的会话来源（评测 eval、RSI 自迭代 rsi 自动跑的不算有人用过指标） */
    public static final Set<String> PEOPLE_SOURCES = Set.of("web", "mcp", "feishu", "wecom", "dingtalk", "webhook");

    private final MetricDefMapper metricMapper;
    private final IndexService indexService;
    private final MetricAutoConfigMapper autoConfigMapper;
    private final ApplicationEventPublisher events;

    /** 是否开启了「按提问频次自动解析」（没有配置时默认开启）：开启后问数时新出现的指标不立刻登记 */
    public boolean autoParseEnabled(String spaceId) {
        MetricAutoConfig c = autoConfigMapper.selectById(spaceId);
        return c == null || !Boolean.FALSE.equals(c.getEnabled());
    }

    public MetricDef get(String spaceId, Long id) {
        MetricDef m = id == null ? null : metricMapper.selectById(id);
        if (m == null || !m.getSpaceId().equals(spaceId)) throw BizException.notFound("指标");
        return m;
    }

    public MetricDef byCode(String spaceId, String code) {
        if (code == null || code.isBlank()) return null;
        return metricMapper.selectOne(new LambdaQueryWrapper<MetricDef>()
                .eq(MetricDef::getSpaceId, spaceId).eq(MetricDef::getCode, code.trim()).last("limit 1"));
    }

    /** 新建（in.id 为空）或更新；编码留空自动生成 m_xxx；保存后重建向量索引。AI 登记、自动解析、回收站恢复走这里（依赖关系宽松处理） */
    public MetricDef save(String spaceId, MetricDef in, Long userId) {
        return save(spaceId, in, userId, false);
    }

    /**
     * strict=true（页面上新建 / 编辑）：复合指标必须选至少一个派生指标作为依赖。
     * strict=false（AI 登记、自动解析、恢复）：没有依赖也允许，引用了不存在的指标直接丢掉。
     */
    public MetricDef save(String spaceId, MetricDef in, Long userId, boolean strict) {
        BizException.check(in.getName() != null && !in.getName().isBlank(), "指标名称不能为空");
        normalize(in);
        if (in.getId() == null) {
            in.setDependsOn(checkDepends(spaceId, null, in.getMetricType(), in.getDependsOn(), strict));
            in.setSpaceId(spaceId);
            String code = in.getCode() == null || in.getCode().isBlank() ? genCode(spaceId, in.getName()) : in.getCode().trim();
            BizException.check(code.matches("^[A-Za-z][A-Za-z0-9_]{1,62}$"), "编码须以字母开头，只能包含字母、数字、下划线");
            BizException.check(byCode(spaceId, code) == null, "指标编码已存在: " + code);
            in.setCode(code);
            if (in.getStatus() == null) in.setStatus("active");
            if (in.getSource() == null) in.setSource("manual");
            in.setIndexStatus("pending");
            in.setUseCount(0);
            // 使用 / 清理相关的字段只由系统维护（恢复回收站里的指标时由 MetricCleanupService 补回使用记录）
            in.setLastUsedAt(null);
            in.setLastMaintainedAt(null);
            in.setCleanupAt(null);
            if (in.getKeepForever() == null) in.setKeepForever(false);
            // 白名单的原因 / 时间只跟着白名单走（恢复回收站里的指标时由 MetricCleanupService 补回）
            if (!in.getKeepForever()) {
                in.setWhitelistReason(null);
                in.setWhitelistedBy(null);
                in.setWhitelistedAt(null);
            }
            in.setCreatedBy(userId);
            in.setUpdatedBy(userId);
            metricMapper.insert(in);
            indexService.indexMetric(in);
            events.publishEvent(new MetricChangedEvent(spaceId, in.getId(), false));
            return in;
        }
        MetricDef cur = get(spaceId, in.getId());
        // 改类型前看下游：原子指标被派生指标基于、派生指标被复合指标依赖时，类型不能随便改，否则下游的依赖就不成立了
        if (!in.getMetricType().equals(cur.getMetricType())) {
            List<MetricDef> down = dependents(spaceId, cur.getId());
            BizException.check(down.isEmpty(), "「" + cur.getName() + "」被 " + down.size() + " 个指标依赖（" + names(down)
                    + "），改类型会让它们的依赖不成立；先调整这些指标的依赖再改");
        }
        // 没传依赖（不是页面编辑的路径）就沿用原来的，按新类型重新校验
        cur.setDependsOn(checkDepends(spaceId, cur.getId(), in.getMetricType(), in.getDependsOn() != null ? in.getDependsOn() : cur.getDependsOn(), strict));
        cur.setName(in.getName().trim());
        cur.setMetricType(in.getMetricType());
        cur.setUnit(in.getUnit());
        cur.setPeriod(in.getPeriod());
        cur.setDomain(in.getDomain());
        cur.setSecurityLevel(in.getSecurityLevel());
        cur.setDimensions(in.getDimensions());
        cur.setSourceTables(in.getSourceTables());
        cur.setCaliber(in.getCaliber());
        cur.setCaliberSql(in.getCaliberSql());
        cur.setPluginId(in.getPluginId());
        cur.setTimeColumn(in.getTimeColumn());
        cur.setSynonyms(in.getSynonyms());
        if (in.getStatus() != null) cur.setStatus(in.getStatus());
        cur.setUpdatedBy(userId);
        // 有人改过指标，低频清理重新计时（已标记待清理的由 MetricCleanupService 收到事件后取消标记）
        cur.setLastMaintainedAt(java.time.LocalDateTime.now());
        metricMapper.updateById(cur);
        indexService.indexMetric(cur);
        events.publishEvent(new MetricChangedEvent(spaceId, cur.getId(), false));
        return cur;
    }

    /**
     * 由 AI 产出的指标（问数时自动生成 source=ai_generated / 读取 SQL 登记 source=sql_import）落库。
     * 同编码或同名指标已存在时不覆盖人工维护的内容，直接返回已有指标。
     * metric 字段兼容下划线与驼峰：name, code, metric_type, unit, period, domain, dimensions, source_tables,
     * caliber, caliber_sql, time_column, synonyms, security_level。
     */
    public MetricDef registerDraft(String spaceId, JsonNode metric, String source, Long userId, Long pluginId) {
        String name = text(metric, "name", null);
        if (name == null || name.isBlank()) return null;
        String code = text(metric, "code", null);
        MetricDef exist = byCode(spaceId, code);
        if (exist == null) {
            exist = metricMapper.selectOne(new LambdaQueryWrapper<MetricDef>()
                    .eq(MetricDef::getSpaceId, spaceId).eq(MetricDef::getName, name.trim()).last("limit 1"));
        }
        if (exist != null) return exist;

        MetricDef m = new MetricDef();
        m.setName(name.trim());
        if (code != null && code.matches("^[A-Za-z][A-Za-z0-9_]{1,62}$")) m.setCode(code);
        m.setMetricType(text(metric, "metric_type", text(metric, "metricType", "atomic")));
        m.setUnit(text(metric, "unit", null));
        m.setPeriod(text(metric, "period", "day"));
        m.setDomain(text(metric, "domain", null));
        m.setSecurityLevel(text(metric, "security_level", text(metric, "securityLevel", "L1")));
        m.setDimensions(array(metric, "dimensions", null));
        m.setSourceTables(array(metric, "source_tables", "sourceTables"));
        m.setCaliber(text(metric, "caliber", null));
        m.setCaliberSql(text(metric, "caliber_sql", text(metric, "caliberSql", null)));
        m.setTimeColumn(text(metric, "time_column", text(metric, "timeColumn", null)));
        m.setSynonyms(array(metric, "synonyms", null));
        m.setPluginId(pluginId);
        m.setSource(source == null ? "ai_generated" : source);
        m.setStatus("active");
        try {
            return save(spaceId, m, userId);
        } catch (Exception e) {
            log.warn("register metric draft '{}' failed: {}", name, e.getMessage());
            return null;
        }
    }

    public void delete(MetricDef m) {
        List<MetricDef> down = dependents(m.getSpaceId(), m.getId());
        BizException.check(down.isEmpty(), "「" + m.getName() + "」被 " + down.size() + " 个指标依赖（" + names(down) + "），先解除这些依赖再删除");
        indexService.deleteMetric(m);
        metricMapper.deleteById(m.getId());
        events.publishEvent(new MetricChangedEvent(m.getSpaceId(), m.getId(), true));
    }

    /**
     * 问数命中后累加使用次数。people=true（真人提问：网页、飞书等通道、对外 MCP）时记下最近使用时间，
     * 评测 / RSI 自动跑的问数只计次数、不算有人用过（低频清理看的是最近使用时间）。
     * 显式写回 updated_at，避免问数命中把「更新时间」刷成现在。
     */
    public void touch(String spaceId, Collection<String> codes, boolean people) {
        if (codes == null || codes.isEmpty()) return;
        // 已被标记待清理的，用过之后要马上取消标记：发事件交给 MetricCleanupService（它会记一条清理记录）
        List<MetricDef> flagged = people ? metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId)
                .in(MetricDef::getCode, codes).isNotNull(MetricDef::getCleanupAt).select(MetricDef::getId)) : List.of();
        LambdaUpdateWrapper<MetricDef> w = new LambdaUpdateWrapper<MetricDef>()
                .eq(MetricDef::getSpaceId, spaceId).in(MetricDef::getCode, codes).setSql("use_count = use_count + 1");
        if (people) w.set(MetricDef::getLastUsedAt, java.time.LocalDateTime.now());
        metricMapper.update(null, w.setSql("updated_at = updated_at"));
        for (MetricDef f : flagged) events.publishEvent(new MetricChangedEvent(spaceId, f.getId(), false));
    }

    public void touch(String spaceId, Collection<String> codes) {
        touch(spaceId, codes, true);
    }

    /** 试跑口径、定时任务取数、自动解析发现同口径被问到：记下最近使用时间（不改使用次数和更新时间） */
    public void markUsed(Long metricId) {
        if (metricId == null) return;
        metricMapper.update(null, new LambdaUpdateWrapper<MetricDef>().eq(MetricDef::getId, metricId)
                .set(MetricDef::getLastUsedAt, java.time.LocalDateTime.now()).setSql("updated_at = updated_at"));
        MetricDef m = metricMapper.selectById(metricId);
        if (m != null && m.getCleanupAt() != null) events.publishEvent(new MetricChangedEvent(m.getSpaceId(), metricId, false));
    }

    /** 自动编码：m_ + 8 位随机小写字母数字，保证空间内唯一 */
    public String genCode(String spaceId, String name) {
        String alphabet = "abcdefghijklmnopqrstuvwxyz0123456789";
        java.security.SecureRandom rnd = new java.security.SecureRandom();
        for (int i = 0; i < 20; i++) {
            StringBuilder sb = new StringBuilder("m_");
            for (int j = 0; j < 8; j++) sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
            if (byCode(spaceId, sb.toString()) == null) return sb.toString();
        }
        return "m_" + Long.toString(System.nanoTime(), 36);
    }

    public List<String> domains(String spaceId) {
        return metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId)
                        .isNotNull(MetricDef::getDomain).select(MetricDef::getDomain)).stream()
                .map(MetricDef::getDomain).filter(d -> d != null && !d.isBlank()).distinct().sorted().toList();
    }

    // ------------------------------------------------------------------ 依赖关系（指标血缘）

    private static final java.util.Map<String, String> TYPE_CN = java.util.Map.of("atomic", "原子指标", "derived", "派生指标", "composite", "复合指标");

    /**
     * 校验并规整依赖：
     * 原子指标没有指标依赖（直接来自数据表）；派生指标基于一个原子指标（可不填）；复合指标依赖参与计算的派生指标。
     * 类型这样约束之后，依赖关系天然是「原子 → 派生 → 复合」的有向无环图，不会出现环。
     */
    public ArrayNode checkDepends(String spaceId, Long selfId, String type, JsonNode raw, boolean strict) {
        java.util.LinkedHashSet<Long> ids = new java.util.LinkedHashSet<>();
        if (raw != null && raw.isArray()) {
            for (JsonNode x : raw) {
                long v = x.isNumber() ? x.asLong() : x.asText("").matches("^\\d{1,18}$") ? Long.parseLong(x.asText()) : 0;
                if (v > 0 && (selfId == null || v != selfId)) ids.add(v);
            }
        }
        if ("atomic".equals(type)) return Json.arr();
        BizException.check(ids.size() <= 20, "依赖的指标最多 20 个");
        java.util.Map<Long, MetricDef> found = new java.util.LinkedHashMap<>();
        if (!ids.isEmpty()) {
            for (MetricDef d : metricMapper.selectList(new LambdaQueryWrapper<MetricDef>()
                    .select(MetricDef::getId, MetricDef::getName, MetricDef::getMetricType, MetricDef::getSpaceId)
                    .eq(MetricDef::getSpaceId, spaceId).in(MetricDef::getId, ids))) {
                found.put(d.getId(), d);
            }
        }
        ArrayNode out = Json.arr();
        String need = "derived".equals(type) ? "atomic" : "derived";
        for (Long id : ids) {
            MetricDef d = found.get(id);
            if (d == null || !need.equals(d.getMetricType())) {
                // 宽松模式（AI 登记、自动解析、回收站恢复）：不存在或类型对不上的依赖直接丢掉，不让整个保存失败
                if (!strict) continue;
                BizException.check(d != null, "依赖的指标不存在或不在当前空间：#" + id);
                String what = TYPE_CN.getOrDefault(d.getMetricType(), d.getMetricType());
                throw new BizException("derived".equals(type) ? "派生指标要基于原子指标：「" + d.getName() + "」是" + what
                        : "复合指标只能依赖派生指标：「" + d.getName() + "」是" + what);
            }
            out.add(id);
            if ("derived".equals(type) && !strict) break;
        }
        if ("derived".equals(type)) BizException.check(out.size() <= 1, "派生指标只能基于一个原子指标");
        if ("composite".equals(type) && strict) BizException.check(out.size() > 0, "复合指标需要依赖派生指标：请至少选择一个参与计算的派生指标");
        return out;
    }

    /** 依赖这个指标的下游指标（派生指标基于它、复合指标用到它） */
    public List<MetricDef> dependents(String spaceId, Long id) {
        if (id == null) return List.of();
        return metricMapper.selectList(new LambdaQueryWrapper<MetricDef>()
                .select(MetricDef::getId, MetricDef::getName, MetricDef::getCode, MetricDef::getMetricType)
                .eq(MetricDef::getSpaceId, spaceId).apply("JSON_CONTAINS(depends_on, {0})", String.valueOf(id)));
    }

    private static String names(List<MetricDef> list) {
        String s = list.stream().limit(3).map(x -> "「" + x.getName() + "」").collect(java.util.stream.Collectors.joining(""));
        return list.size() > 3 ? s + " 等" : s;
    }

    /**
     * 血缘：从这个指标往上找到原子指标和数据表，往下找到用到它的派生 / 复合指标。
     * 返回 {focusId, nodes:[{key, kind: table|metric, id?, code?, name, metricType?, status?, unit?, domain?, focus?}], edges:[{from, to}]}
     */
    public com.fasterxml.jackson.databind.node.ObjectNode lineage(String spaceId, Long id) {
        MetricDef focus = get(spaceId, id);
        List<MetricDef> all = metricMapper.selectList(new LambdaQueryWrapper<MetricDef>()
                .select(MetricDef::getId, MetricDef::getCode, MetricDef::getName, MetricDef::getMetricType, MetricDef::getUnit,
                        MetricDef::getDomain, MetricDef::getStatus, MetricDef::getSourceTables, MetricDef::getDependsOn, MetricDef::getCaliber)
                .eq(MetricDef::getSpaceId, spaceId));
        java.util.Map<Long, MetricDef> byId = new java.util.HashMap<>();
        java.util.Map<Long, List<Long>> children = new java.util.HashMap<>();
        for (MetricDef m : all) byId.put(m.getId(), m);
        for (MetricDef m : all) {
            for (Long p : depIds(m)) children.computeIfAbsent(p, k -> new java.util.ArrayList<>()).add(m.getId());
        }
        java.util.LinkedHashSet<Long> picked = new java.util.LinkedHashSet<>();
        picked.add(focus.getId());
        // 往上：依赖链（复合 → 派生 → 原子）
        java.util.ArrayDeque<Long> q = new java.util.ArrayDeque<>(List.of(focus.getId()));
        while (!q.isEmpty() && picked.size() < 60) {
            MetricDef m = byId.get(q.poll());
            if (m == null) continue;
            for (Long p : depIds(m)) if (byId.containsKey(p) && picked.add(p)) q.add(p);
        }
        boolean truncated = !q.isEmpty();
        java.util.Set<Long> upstream = new java.util.HashSet<>(picked);
        // 往下：谁用到了它
        q.clear();
        q.add(focus.getId());
        while (!q.isEmpty() && picked.size() < 60) {
            for (Long c : children.getOrDefault(q.poll(), List.of())) if (picked.add(c)) q.add(c);
        }
        truncated = truncated || !q.isEmpty();
        com.fasterxml.jackson.databind.node.ObjectNode out = Json.obj();
        ArrayNode nodes = Json.arr();
        ArrayNode edges = Json.arr();
        // 小写去重，显示用第一次出现时的写法
        java.util.Map<String, String> tables = new java.util.LinkedHashMap<>();
        for (Long mid : picked) {
            MetricDef m = byId.get(mid);
            if (m == null) continue;
            com.fasterxml.jackson.databind.node.ObjectNode n = Json.obj().put("key", "m:" + m.getId()).put("kind", "metric").put("id", m.getId())
                    .put("code", m.getCode()).put("name", m.getName()).put("metricType", m.getMetricType()).put("status", m.getStatus())
                    .put("unit", m.getUnit()).put("domain", m.getDomain()).put("caliber", m.getCaliber());
            if (m.getId().equals(focus.getId())) n.put("focus", true);
            nodes.add(n);
            List<Long> deps = depIds(m).stream().filter(picked::contains).toList();
            for (Long p : deps) edges.add(Json.obj().put("from", "m:" + p).put("to", "m:" + m.getId()));
            // 上游链路的起点（没有指标依赖的）连到它的来源表
            if (upstream.contains(mid) && depIds(m).isEmpty() && m.getSourceTables() != null) {
                java.util.Set<String> seen = new java.util.HashSet<>();
                for (JsonNode t : m.getSourceTables()) {
                    String raw = t.asText("").trim();
                    String key = raw.toLowerCase();
                    if (key.isEmpty() || !seen.add(key)) continue;
                    tables.putIfAbsent(key, raw);
                    edges.add(Json.obj().put("from", "t:" + key).put("to", "m:" + m.getId()));
                }
            }
        }
        tables.forEach((key, raw) -> nodes.add(Json.obj().put("key", "t:" + key).put("kind", "table").put("name", raw)));
        out.put("focusId", focus.getId());
        out.set("nodes", nodes);
        out.set("edges", edges);
        out.put("upstream", upstream.size() - 1);
        out.put("downstream", picked.size() - upstream.size());
        // 上下游太多时只取前 60 个指标
        out.put("truncated", truncated);
        return out;
    }

    private static List<Long> depIds(MetricDef m) {
        List<Long> out = new java.util.ArrayList<>();
        if (m.getDependsOn() != null && m.getDependsOn().isArray()) for (JsonNode x : m.getDependsOn()) if (x.asLong(0) > 0) out.add(x.asLong());
        return out;
    }

    private void normalize(MetricDef m) {
        if (m.getMetricType() == null || !TYPES.contains(m.getMetricType())) m.setMetricType("atomic");
        if (m.getPeriod() == null || !PERIODS.contains(m.getPeriod())) m.setPeriod("day");
        if (m.getSecurityLevel() == null || !LEVELS.contains(m.getSecurityLevel())) m.setSecurityLevel("L1");
        if (m.getDimensions() == null || !m.getDimensions().isArray()) m.setDimensions(Json.arr());
        if (m.getSourceTables() == null || !m.getSourceTables().isArray()) m.setSourceTables(Json.arr());
        if (m.getSynonyms() == null || !m.getSynonyms().isArray()) m.setSynonyms(Json.arr());
        if (m.getUnit() != null && m.getUnit().isBlank()) m.setUnit(null);
        if (m.getDomain() != null && m.getDomain().isBlank()) m.setDomain(null);
    }

    private static String text(JsonNode n, String field, String def) {
        JsonNode v = n == null ? null : n.get(field);
        if (v == null || v.isNull()) return def;
        String s = v.asText();
        return s.isBlank() ? def : s;
    }

    /** 取数组字段；也接受逗号分隔的字符串 */
    private static ArrayNode array(JsonNode n, String field, String alt) {
        JsonNode v = n == null ? null : n.get(field);
        if ((v == null || v.isNull()) && alt != null && n != null) v = n.get(alt);
        ArrayNode a = Json.arr();
        if (v == null || v.isNull()) return a;
        if (v.isArray()) v.forEach(x -> {
            if (!x.asText().isBlank()) a.add(x.asText().trim());
        });
        else for (String s : v.asText().split("[,，、]")) if (!s.isBlank()) a.add(s.trim());
        return a;
    }
}
