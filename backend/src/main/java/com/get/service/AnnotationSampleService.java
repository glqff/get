package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.Agent;
import com.get.entity.ChatTurn;
import com.get.entity.EvalEntities.AnnotationSample;
import com.get.entity.EvalEntities.EvalResult;
import com.get.mapper.Mappers.AnnotationSampleMapper;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.EvalResultMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 人工打标的抽样：按比例从某个 Agent 参与过的记录里随机抽一批（还没有人工标注的），存成「抽样批次」，
 * 待标注列表可以只看这一批，方便抽检。source=turn 抽问数回合，source=eval 抽模型评测结果。
 */
@Service
@RequiredArgsConstructor
public class AnnotationSampleService {
    /** 一次最多从多少条里抽、最多抽多少条 */
    public static final int MAX_POOL = 20000;
    public static final int MAX_PICK = 1000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AnnotationSampleMapper sampleMapper;
    private final ChatTurnMapper turnMapper;
    private final EvalResultMapper resultMapper;
    private final AgentLinkService links;
    private final SpaceService spaceService;
    private final JdbcTemplate jdbc;

    public static String source(String s) {
        return "eval".equals(s) ? "eval" : "turn";
    }

    /** 符合条件、还没有人工标注的记录 id（新的在前，最多 MAX_POOL 条） */
    public List<Long> pool(String spaceId, String source, String agentId, int days) {
        LocalDateTime from = days > 0 ? LocalDateTime.now().minusDays(days) : null;
        if ("eval".equals(source)) {
            LambdaQueryWrapper<EvalResult> w = new LambdaQueryWrapper<EvalResult>().select(EvalResult::getId)
                    .eq(EvalResult::getSpaceId, spaceId).eq(EvalResult::getStatus, "success").isNotNull(EvalResult::getTurnId)
                    .apply("NOT EXISTS (SELECT 1 FROM eval_annotation a WHERE a.eval_result_id = eval_result.id)");
            if (from != null) w.ge(EvalResult::getCreatedAt, from);
            if (agentId != null) w.apply("EXISTS (SELECT 1 FROM agent_run r WHERE r.turn_id = eval_result.turn_id AND r.agent_id = {0})", agentId);
            w.orderByDesc(EvalResult::getId).last("limit " + MAX_POOL);
            return resultMapper.selectList(w).stream().map(EvalResult::getId).toList();
        }
        LambdaQueryWrapper<ChatTurn> w = new LambdaQueryWrapper<ChatTurn>().select(ChatTurn::getId)
                .eq(ChatTurn::getSpaceId, spaceId).eq(ChatTurn::getStatus, "success").in(ChatTurn::getIntent, AnnotationService.BI_INTENTS)
                .apply("NOT EXISTS (SELECT 1 FROM eval_annotation a WHERE a.turn_id = chat_turn.id)")
                .apply("session_id NOT IN (SELECT id FROM chat_session WHERE space_id = {0} AND source IN ('eval','rsi'))", spaceId);
        if (from != null) w.ge(ChatTurn::getCreatedAt, from);
        if (agentId != null) w.apply("EXISTS (SELECT 1 FROM agent_run r WHERE r.turn_id = chat_turn.id AND r.agent_id = {0})", agentId);
        w.orderByDesc(ChatTurn::getId).last("limit " + MAX_POOL);
        return turnMapper.selectList(w).stream().map(ChatTurn::getId).toList();
    }

    /** 校验 Agent 属于本空间；空字符串 = 不限 Agent，返回 null */
    public Agent agent(String spaceId, String agentId) {
        if (agentId == null || agentId.isBlank()) return null;
        Agent a = links.agents(spaceId).get(agentId.trim());
        if (a == null) throw BizException.notFound("Agent");
        return a;
    }

    /** 按比例算抽几条：至少 1 条（有记录时），不超过上限 */
    public static int pickCount(int pool, BigDecimal percent, int limit) {
        if (pool <= 0) return 0;
        int n = percent.multiply(BigDecimal.valueOf(pool)).divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP).intValue();
        return Math.max(1, Math.min(Math.min(n, pool), limit));
    }

    /** body: {source, agentId?, days, percent(0.1~100), limit(1~1000), name?} */
    public AnnotationSample create(String spaceId, Long userId, JsonNode body) {
        String source = source(body.path("source").asText("turn"));
        Agent agent = agent(spaceId, body.path("agentId").asText(""));
        int days = Math.max(0, Math.min(365, body.path("days").asInt(30)));
        BigDecimal percent;
        try {
            percent = new BigDecimal(body.path("percent").asText("10")).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            throw new BizException(400, "抽样比例要填数字");
        }
        BizException.check(percent.compareTo(new BigDecimal("0.1")) >= 0 && percent.compareTo(BigDecimal.valueOf(100)) <= 0, "抽样比例在 0.1% ~ 100% 之间");
        int limit = Math.max(1, Math.min(MAX_PICK, body.path("limit").asInt(100)));

        List<Long> pool = new ArrayList<>(pool(spaceId, source, agent == null ? null : agent.getId(), days));
        BizException.check(!pool.isEmpty(), "符合条件、还没有人工标注的记录是 0 条，换个 Agent 或放宽时间范围再试");
        int k = pickCount(pool.size(), percent, limit);
        Collections.shuffle(pool, RANDOM);
        List<Long> picked = new ArrayList<>(pool.subList(0, k));
        picked.sort(Collections.reverseOrder());

        String name = body.path("name").asText("").trim();
        if (name.isEmpty()) {
            name = (agent == null ? "全部 Agent" : agent.getName()) + " · " + (days > 0 ? "最近 " + days + " 天" : "不限时间")
                    + " · " + percent.stripTrailingZeros().toPlainString() + "%";
        }
        AnnotationSample s = new AnnotationSample();
        s.setSpaceId(spaceId);
        s.setName(name.length() > 128 ? name.substring(0, 128) : name);
        s.setSource(source);
        s.setAgentId(agent == null ? null : agent.getId());
        s.setAgentName(agent == null ? null : agent.getName());
        s.setDays(days);
        s.setPercent(percent);
        s.setPoolSize(pool.size());
        ArrayNode ids = Json.arr();
        picked.forEach(ids::add);
        s.setItemIds(ids);
        s.setCreatedBy(userId);
        sampleMapper.insert(s);
        return sampleMapper.selectById(s.getId());
    }

    public AnnotationSample own(String spaceId, Long id) {
        AnnotationSample s = id == null ? null : sampleMapper.selectById(id);
        if (s == null || !spaceId.equals(s.getSpaceId())) throw BizException.notFound("抽样批次");
        return s;
    }

    public static List<Long> items(AnnotationSample s) {
        List<Long> out = new ArrayList<>();
        if (s.getItemIds() != null) s.getItemIds().forEach(n -> { if (n.canConvertToLong()) out.add(n.asLong()); });
        return out;
    }

    /** 最近的抽样批次（最多 50 个），带进度：抽中几条、已经标注了几条 */
    public List<ObjectNode> list(String spaceId) {
        List<AnnotationSample> rows = sampleMapper.selectList(new LambdaQueryWrapper<AnnotationSample>()
                .eq(AnnotationSample::getSpaceId, spaceId).orderByDesc(AnnotationSample::getId).last("limit 50"));
        Map<Long, ObjectNode> users = new HashMap<>();
        List<ObjectNode> out = new ArrayList<>();
        for (AnnotationSample s : rows) out.add(view(s, users));
        return out;
    }

    public ObjectNode view(AnnotationSample s, Map<Long, ObjectNode> users) {
        ObjectNode o = Json.obj();
        o.put("id", s.getId());
        o.put("name", s.getName());
        o.put("source", s.getSource());
        o.put("agentId", s.getAgentId());
        o.put("agentName", s.getAgentName());
        o.put("days", s.getDays());
        o.put("percent", s.getPercent());
        o.put("poolSize", s.getPoolSize());
        List<Long> ids = items(s);
        o.put("total", ids.size());
        o.put("done", annotated(s.getSpaceId(), s.getSource(), ids));
        o.set("createdAt", Json.tree(s.getCreatedAt()));
        o.set("creator", s.getCreatedBy() == null ? null : users.computeIfAbsent(s.getCreatedBy(), spaceService::userBrief));
        return o;
    }

    /** 这批里已经有人工标注的条数 */
    private long annotated(String spaceId, String source, List<Long> ids) {
        if (ids.isEmpty()) return 0;
        List<Object> args = new ArrayList<>();
        args.add(spaceId);
        args.addAll(ids);
        String col = "eval".equals(source) ? "eval_result_id" : "turn_id";
        Long n = jdbc.queryForObject("SELECT COUNT(DISTINCT " + col + ") FROM eval_annotation WHERE space_id = ? AND " + col
                + " IN (" + AgentLinkService.marks(ids.size()) + ")", Long.class, args.toArray());
        return n == null ? 0 : n;
    }

    public void delete(String spaceId, Long id) {
        sampleMapper.deleteById(own(spaceId, id).getId());
    }
}
