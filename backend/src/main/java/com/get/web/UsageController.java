package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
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
import com.get.entity.AgentRun;
import com.get.mapper.Mappers.AgentMapper;
import com.get.mapper.Mappers.AgentRunMapper;
import com.get.service.AgentService;
import com.get.service.SpaceService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用量：按天 / Agent / 模型 / 用户 / 触发来源 / 意图聚合 agent_run（主 Agent、记忆 Agent、扩展 Agent、评测等全部模型消耗）。
 * 可以按 用户 / Agent / 模型 / 来源 过滤，四个条件同时生效，作用于汇总、趋势、各维度分布和执行记录。
 */
@RestController
@RequestMapping("/api/usage")
@RequiredArgsConstructor
public class UsageController {
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final JdbcTemplate jdbc;
    private final AgentRunMapper runMapper;
    private final AgentMapper agentMapper;
    private final SpaceService spaceService;
    private final AgentService agentService;

    /** 过滤值里的「没有」：用户 = 系统 / 消息通道（没有登录用户），模型 = 未记录模型 */
    private static final String NONE = "none";

    /** 用户 / Agent / 模型 / 来源 四个过滤条件，都可以不填 */
    private record Filter(String userId, String agentId, String modelRef, String trigger) {
        static Filter of(String userId, String agentId, String modelRef, String trigger) {
            return new Filter(clean(userId), clean(agentId), clean(modelRef), clean(trigger));
        }

        /** 追加到 WHERE 后面的条件（列名都带 r. 前缀），值都走占位符 */
        String sql(List<Object> args) {
            StringBuilder sb = new StringBuilder();
            if (userId != null) {
                if (NONE.equals(userId)) sb.append(" AND r.user_id IS NULL");
                else {
                    sb.append(" AND r.user_id = ?");
                    args.add(userIdOf(userId));
                }
            }
            if (agentId != null) {
                sb.append(" AND r.agent_id = ?");
                args.add(agentId);
            }
            if (modelRef != null) {
                if (NONE.equals(modelRef)) sb.append(" AND (r.model_ref IS NULL OR r.model_ref = '')");
                else {
                    sb.append(" AND r.model_ref = ?");
                    args.add(modelRef);
                }
            }
            if (trigger != null) {
                sb.append(" AND r.trigger_type = ?");
                args.add(trigger);
            }
            return sb.toString();
        }

        private static String clean(String s) {
            return s == null || s.isBlank() ? null : s.trim();
        }
    }

    private static long userIdOf(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            throw new BizException(400, "用户过滤条件不对");
        }
    }

    /** 时间范围的起点（started_at 以本地时间写入，用字符串比较，避免时区换算） */
    private static String fromOf(int days) {
        return LocalDate.now().minusDays(Math.max(1, Math.min(days, 365)) - 1L).atStartOfDay().format(DT);
    }

    private static Object[] args(String spaceId, String from, List<Object> extra) {
        List<Object> all = new ArrayList<>();
        all.add(spaceId);
        all.add(from);
        all.addAll(extra);
        return all.toArray();
    }

    /** 分组行里的维度列怎么读 */
    @FunctionalInterface
    private interface KeyReader {
        void read(ResultSet rs, ObjectNode o) throws SQLException;
    }

    @GetMapping("/summary")
    @RequirePerm(Perm.USAGE_VIEW)
    public R<ObjectNode> summary(@RequestParam(defaultValue = "30") int days,
                                 @RequestParam(required = false) String userId,
                                 @RequestParam(required = false) String agentId,
                                 @RequestParam(required = false) String modelRef,
                                 @RequestParam(required = false) String trigger) {
        String spaceId = UserContext.spaceId();
        int d = Math.max(1, Math.min(days, 365));
        LocalDate today = LocalDate.now();
        LocalDate fromDate = today.minusDays(d - 1L);
        // started_at 以本地时间写入（LocalDateTime），这里用字符串比较，避免时区换算
        String from = fromDate.atStartOfDay().format(DT);
        List<Object> fargs = new ArrayList<>();
        String fsql = Filter.of(userId, agentId, modelRef, trigger).sql(fargs);
        Object[] qargs = args(spaceId, from, fargs);

        ObjectNode out = Json.obj();
        out.put("days", d);
        out.put("from", fromDate.toString());
        out.put("to", today.toString());

        // ---- 汇总
        RowMapper<ObjectNode> totalsMapper = (rs, i) -> {
            ObjectNode o = Json.obj();
            o.put("runs", rs.getLong("runs"));
            o.put("inputTokens", rs.getLong("input_tokens"));
            o.put("outputTokens", rs.getLong("output_tokens"));
            o.put("cacheRead", rs.getLong("cache_read"));
            o.put("cacheWrite", rs.getLong("cache_write"));
            o.put("cost", rs.getBigDecimal("cost"));
            o.put("sessions", rs.getLong("sessions"));
            o.put("users", rs.getLong("users"));
            o.put("modelCalls", rs.getLong("model_calls"));
            o.put("toolCalls", rs.getLong("tool_calls"));
            o.put("avgDurationMs", Math.round(rs.getDouble("avg_duration_ms")));
            o.put("success", rs.getLong("success"));
            o.put("failed", rs.getLong("failed"));
            return o;
        };
        ObjectNode totals = jdbc.queryForObject("""
                SELECT COUNT(*) runs,
                       COALESCE(SUM(input_tokens), 0) input_tokens, COALESCE(SUM(output_tokens), 0) output_tokens,
                       COALESCE(SUM(cache_read), 0) cache_read, COALESCE(SUM(cache_write), 0) cache_write,
                       SUM(cost) cost,
                       COUNT(DISTINCT session_id) sessions, COUNT(DISTINCT user_id) users,
                       COALESCE(SUM(turns), 0) model_calls, COALESCE(SUM(tool_calls), 0) tool_calls,
                       COALESCE(AVG(duration_ms), 0) avg_duration_ms,
                       COALESCE(SUM(status = 'success'), 0) success, COALESCE(SUM(status = 'failed'), 0) failed
                FROM agent_run r WHERE r.space_id = ? AND r.started_at >= ?
                """ + fsql, totalsMapper, qargs);
        out.set("totals", totals == null ? Json.obj() : totals);

        // ---- 按天（补齐没有数据的日期）
        Map<String, ObjectNode> byDate = new HashMap<>();
        jdbc.query("""
                SELECT DATE_FORMAT(started_at, '%Y-%m-%d') d, COUNT(*) runs,
                       COALESCE(SUM(input_tokens), 0) input_tokens, COALESCE(SUM(output_tokens), 0) output_tokens,
                       COALESCE(SUM(cache_read), 0) cache_read, SUM(cost) cost,
                       COALESCE(SUM(status = 'failed'), 0) failed
                FROM agent_run r WHERE r.space_id = ? AND r.started_at >= ?
                """ + fsql + " GROUP BY d ORDER BY d", (RowCallbackHandler) rs -> {
            ObjectNode o = Json.obj();
            o.put("date", rs.getString("d"));
            o.put("runs", rs.getLong("runs"));
            o.put("inputTokens", rs.getLong("input_tokens"));
            o.put("outputTokens", rs.getLong("output_tokens"));
            o.put("cacheRead", rs.getLong("cache_read"));
            o.put("cost", cost(rs));
            o.put("failed", rs.getLong("failed"));
            byDate.put(rs.getString("d"), o);
        }, qargs);
        ArrayNode byDay = Json.arr();
        for (LocalDate day = fromDate; !day.isAfter(today); day = day.plusDays(1)) {
            ObjectNode o = byDate.get(day.toString());
            if (o == null) {
                o = Json.obj();
                o.put("date", day.toString());
                o.put("runs", 0);
                o.put("inputTokens", 0);
                o.put("outputTokens", 0);
                o.put("cacheRead", 0);
                o.put("cost", BigDecimal.ZERO);
                o.put("failed", 0);
            }
            byDay.add(o);
        }
        out.set("byDay", byDay);

        // ---- 各维度
        out.set("byAgent", group("r.agent_id, a.name agent_name, a.kind agent_kind",
                "LEFT JOIN agent a ON a.id = r.agent_id", "", "r.agent_id, a.name, a.kind", spaceId, from, fsql, fargs, (rs, o) -> {
                    o.put("agentId", rs.getString("agent_id"));
                    String name = rs.getString("agent_name");
                    o.put("name", name == null ? "（已删除的 Agent）" : name);
                    o.put("kind", rs.getString("agent_kind"));
                }));
        out.set("byModel", group("r.model_ref", "", "", "r.model_ref", spaceId, from, fsql, fargs, (rs, o) -> {
            String ref = rs.getString("model_ref");
            o.put("modelRef", ref == null || ref.isBlank() ? "（未记录模型）" : ref);
        }));
        out.set("byUser", group("r.user_id, u.username, u.display_name",
                "LEFT JOIN sys_user u ON u.id = r.user_id", "", "r.user_id, u.username, u.display_name", spaceId, from, fsql, fargs, (rs, o) -> {
                    long uid = rs.getLong("user_id");
                    if (rs.wasNull()) {
                        o.putNull("userId");
                        o.put("username", "");
                        o.put("displayName", "系统 / 消息通道");
                    } else {
                        o.put("userId", uid);
                        o.put("username", rs.getString("username"));
                        String dn = rs.getString("display_name");
                        o.put("displayName", dn == null ? "（已删除的用户）" : dn);
                    }
                }));
        out.set("byTrigger", group("r.trigger_type", "", "", "r.trigger_type", spaceId, from, fsql, fargs,
                (rs, o) -> o.put("trigger", rs.getString("trigger_type"))));
        out.set("byPurpose", group("r.purpose", "", "", "r.purpose", spaceId, from, fsql, fargs, (rs, o) -> {
            String p = rs.getString("purpose");
            o.put("purpose", p == null || p.isBlank() ? "chat" : p);
        }));
        out.set("byIntent", group("r.intent", "", "AND r.intent IS NOT NULL AND r.intent <> ''", "r.intent", spaceId, from, fsql, fargs,
                (rs, o) -> o.put("intent", rs.getString("intent"))));
        // 过滤器下拉的选项：只按时间范围统计，不受过滤条件影响（选了一个用户，别的用户仍然能选）
        out.set("facets", facets(spaceId, from));
        return R.ok(out);
    }

    /** 过滤器选项：{users, agents, models, triggers}，每项 {value, label, sub?, kind?, runs} */
    private ObjectNode facets(String spaceId, String from) {
        ObjectNode out = Json.obj();

        ArrayNode users = Json.arr();
        jdbc.query("""
                SELECT r.user_id, u.username, u.display_name, COUNT(*) runs FROM agent_run r LEFT JOIN sys_user u ON u.id = r.user_id
                WHERE r.space_id = ? AND r.started_at >= ? GROUP BY r.user_id, u.username, u.display_name ORDER BY runs DESC LIMIT 300
                """, (RowCallbackHandler) rs -> {
            ObjectNode o = Json.obj();
            long uid = rs.getLong("user_id");
            if (rs.wasNull()) {
                o.put("value", NONE);
                o.put("label", "系统 / 消息通道");
                o.put("sub", "没有登录用户的调用");
            } else {
                String dn = rs.getString("display_name");
                String un = rs.getString("username");
                o.put("value", String.valueOf(uid));
                o.put("label", dn == null ? "（已删除的用户）" : dn);
                o.put("sub", un == null ? "#" + uid : "@" + un);
            }
            o.put("runs", rs.getLong("runs"));
            users.add(o);
        }, spaceId, from);
        out.set("users", users);

        // Agent：空间里的 Agent 都列出来（没调用过的也能选），再补上已删除但有记录的
        Map<String, Long> agentRuns = new LinkedHashMap<>();
        jdbc.query("SELECT r.agent_id, COUNT(*) runs FROM agent_run r WHERE r.space_id = ? AND r.started_at >= ? GROUP BY r.agent_id ORDER BY runs DESC",
                (RowCallbackHandler) rs -> agentRuns.put(rs.getString("agent_id"), rs.getLong("runs")), spaceId, from);
        ArrayNode agents = Json.arr();
        Set<String> seen = new HashSet<>();
        for (Agent a : agentService.list(spaceId)) {
            seen.add(a.getId());
            ObjectNode o = Json.obj();
            o.put("value", a.getId());
            o.put("label", a.getName());
            o.put("kind", a.getKind());
            o.put("sub", a.getIdentifier());
            o.put("runs", agentRuns.getOrDefault(a.getId(), 0L));
            agents.add(o);
        }
        agentRuns.forEach((id, n) -> {
            if (id == null || seen.contains(id)) return;
            ObjectNode o = Json.obj();
            o.put("value", id);
            o.put("label", "（已删除的 Agent）");
            o.put("runs", n);
            agents.add(o);
        });
        out.set("agents", agents);

        // 模型：NULL 和空串都算「未记录模型」
        Map<String, Long> models = new LinkedHashMap<>();
        jdbc.query("SELECT r.model_ref, COUNT(*) runs FROM agent_run r WHERE r.space_id = ? AND r.started_at >= ? GROUP BY r.model_ref ORDER BY runs DESC LIMIT 300",
                (RowCallbackHandler) rs -> {
                    String ref = rs.getString("model_ref");
                    models.merge(ref == null || ref.isBlank() ? NONE : ref, rs.getLong("runs"), Long::sum);
                }, spaceId, from);
        ArrayNode modelArr = Json.arr();
        models.forEach((ref, n) -> {
            ObjectNode o = Json.obj();
            o.put("value", ref);
            o.put("label", NONE.equals(ref) ? "（未记录模型）" : ref);
            o.put("runs", n);
            modelArr.add(o);
        });
        out.set("models", modelArr);

        ArrayNode triggers = Json.arr();
        jdbc.query("SELECT r.trigger_type, COUNT(*) runs FROM agent_run r WHERE r.space_id = ? AND r.started_at >= ? GROUP BY r.trigger_type ORDER BY runs DESC",
                (RowCallbackHandler) rs -> {
                    String t = rs.getString("trigger_type");
                    if (t == null || t.isBlank()) return;
                    ObjectNode o = Json.obj();
                    o.put("value", t);
                    o.put("label", t);
                    o.put("runs", rs.getLong("runs"));
                    triggers.add(o);
                }, spaceId, from);
        out.set("triggers", triggers);
        return out;
    }

    /** 执行记录明细（分页）。userId / agentId / modelRef / trigger 和汇总的过滤条件一致；days 不填 = 不限时间 */
    @GetMapping("/runs")
    @RequirePerm(Perm.USAGE_VIEW)
    public R<PageResult<ObjectNode>> runs(@RequestParam(required = false) String agentId,
                                          @RequestParam(required = false) String status,
                                          @RequestParam(required = false) String trigger,
                                          @RequestParam(required = false) String purpose,
                                          @RequestParam(required = false) String userId,
                                          @RequestParam(required = false) String modelRef,
                                          @RequestParam(required = false) Integer days,
                                          @RequestParam(defaultValue = "1") long page,
                                          @RequestParam(defaultValue = "20") long size) {
        String spaceId = UserContext.spaceId();
        LambdaQueryWrapper<AgentRun> w = new LambdaQueryWrapper<AgentRun>().eq(AgentRun::getSpaceId, spaceId);
        if (days != null && days > 0) w.apply("started_at >= {0}", fromOf(days));
        if (userId != null && !userId.isBlank()) {
            if (NONE.equals(userId.trim())) w.isNull(AgentRun::getUserId);
            else w.eq(AgentRun::getUserId, userIdOf(userId));
        }
        if (modelRef != null && !modelRef.isBlank()) {
            if (NONE.equals(modelRef.trim())) w.and(x -> x.isNull(AgentRun::getModelRef).or().eq(AgentRun::getModelRef, ""));
            else w.eq(AgentRun::getModelRef, modelRef.trim());
        }
        if (agentId != null && !agentId.isBlank()) w.eq(AgentRun::getAgentId, agentId.trim());
        if (status != null && !status.isBlank()) w.eq(AgentRun::getStatus, status.trim());
        if (trigger != null && !trigger.isBlank()) w.eq(AgentRun::getTriggerType, trigger.trim());
        if (purpose != null && !purpose.isBlank()) w.eq(AgentRun::getPurpose, purpose.trim());
        w.orderByDesc(AgentRun::getStartedAt).orderByDesc(AgentRun::getId);
        Page<AgentRun> pg = runMapper.selectPage(new Page<AgentRun>(Math.max(1, page), Math.min(Math.max(1, size), 200)), w);

        Map<String, Agent> agents = new HashMap<>();
        for (Agent a : agentMapper.selectList(new LambdaQueryWrapper<Agent>().eq(Agent::getSpaceId, spaceId))) agents.put(a.getId(), a);
        Map<Long, ObjectNode> users = new HashMap<>();
        PageResult<ObjectNode> result = PageResult.of(pg, r -> {
            ObjectNode o = (ObjectNode) Json.tree(r);
            Agent a = agents.get(r.getAgentId());
            o.put("agentName", a == null ? "" : a.getName());
            o.put("agentKind", a == null ? "" : a.getKind());
            if (r.getUserId() != null) {
                ObjectNode u = users.computeIfAbsent(r.getUserId(), spaceService::userBrief);
                if (u != null) o.set("user", u);
            }
            return o;
        });
        return R.ok(result);
    }

    // ------------------------------------------------------------------ 辅助

    /** 按某个维度聚合；SQL 片段全部是代码里的常量，过滤条件的值走占位符，没有拼接用户输入 */
    private ArrayNode group(String keys, String joins, String extraWhere, String groupBy, String spaceId, String from,
                            String fsql, List<Object> fargs, KeyReader reader) {
        String sql = "SELECT " + keys + ", COUNT(*) runs,"
                + " COALESCE(SUM(r.input_tokens), 0) input_tokens, COALESCE(SUM(r.output_tokens), 0) output_tokens,"
                + " COALESCE(SUM(r.cache_read), 0) cache_read, SUM(r.cost) cost,"
                + " COALESCE(AVG(r.duration_ms), 0) avg_duration_ms, COALESCE(SUM(r.status = 'failed'), 0) failed"
                + " FROM agent_run r " + joins
                + " WHERE r.space_id = ? AND r.started_at >= ? " + extraWhere + fsql
                + " GROUP BY " + groupBy + " ORDER BY runs DESC LIMIT 100";
        RowMapper<ObjectNode> mapper = (rs, i) -> {
            ObjectNode o = Json.obj();
            reader.read(rs, o);
            o.put("runs", rs.getLong("runs"));
            o.put("inputTokens", rs.getLong("input_tokens"));
            o.put("outputTokens", rs.getLong("output_tokens"));
            o.put("cacheRead", rs.getLong("cache_read"));
            o.put("cost", cost(rs));
            o.put("avgDurationMs", Math.round(rs.getDouble("avg_duration_ms")));
            o.put("failed", rs.getLong("failed"));
            return o;
        };
        List<ObjectNode> rows = jdbc.query(sql, mapper, args(spaceId, from, fargs));
        ArrayNode a = Json.arr();
        rows.forEach(a::add);
        return a;
    }

    /** 没有任何已定价的执行时 SUM(cost) 为 NULL，按 0 返回 */
    private static BigDecimal cost(ResultSet rs) throws SQLException {
        BigDecimal c = rs.getBigDecimal("cost");
        return c == null ? BigDecimal.ZERO : c;
    }
}
