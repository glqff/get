package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.PageResult;
import com.get.common.R;
import com.get.entity.Agent;
import com.get.entity.ChatTurn;
import com.get.entity.EvalEntities.EvalAnnotation;
import com.get.entity.EvalEntities.EvalResult;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.EvalAnnotationMapper;
import com.get.mapper.Mappers.EvalResultMapper;
import com.get.service.AgentLinkService;
import com.get.service.AnnotationSampleService;
import com.get.service.AnnotationService;
import com.get.service.SpaceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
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
 * 人工打标：基于模型评测结果复核（mode=eval），或直接对问数回合打标（mode=turn），形成人工审核表。
 * 修正内容可沉淀到用户记忆库（之后被记忆 Agent 拷贝进大模型记忆库），也可加入评测集供 RSI 使用。
 */
@Slf4j
@RestController
@RequestMapping("/api/annotations")
@RequiredArgsConstructor
public class AnnotationController {
    private static final List<String> BI_INTENTS = AnnotationService.BI_INTENTS;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final EvalAnnotationMapper annMapper;
    private final EvalResultMapper resultMapper;
    private final ChatTurnMapper turnMapper;
    private final AnnotationService annotations;
    private final SpaceService spaceService;
    private final JdbcTemplate jdbc;
    private final AgentLinkService links;
    private final AnnotationSampleService samples;

    // ------------------------------------------------------------------ 列表

    /**
     * 人工审核表分页：[{...annotation, turn:{id,question,intent,answer,sessionId}, evalScore, evalPassed, evalSummary, annotator, agents}]。
     * q：问题模糊搜索（被标注回合的原问题或改写后的问题，按空格分词）；agent：Agent 模糊搜索（只看这些 Agent 参与过的回合）。
     */
    @GetMapping
    @RequirePerm(Perm.EVAL_VIEW)
    public R<PageResult<ObjectNode>> list(@RequestParam(required = false) String mode,
                                          @RequestParam(required = false) String label,
                                          @RequestParam(defaultValue = "") String q,
                                          @RequestParam(defaultValue = "") String agent,
                                          @RequestParam(defaultValue = "1") long page,
                                          @RequestParam(defaultValue = "20") long size) {
        String spaceId = UserContext.spaceId();
        long pg = Math.max(1, page), sz = Math.max(1, Math.min(size, 200));
        LambdaQueryWrapper<EvalAnnotation> w = new LambdaQueryWrapper<EvalAnnotation>().eq(EvalAnnotation::getSpaceId, spaceId);
        if (mode != null && !mode.isBlank()) w.eq(EvalAnnotation::getMode, mode);
        if (label != null && !label.isBlank()) w.eq(EvalAnnotation::getLabel, label);
        for (String word : AgentLinkService.words(q)) {
            String like = "%" + word + "%";
            w.apply("EXISTS (SELECT 1 FROM chat_turn t WHERE t.id = eval_annotation.turn_id AND (t.question LIKE {0} OR t.rewritten LIKE {1}))", like, like);
        }
        Map<String, Agent> agents = links.agents(spaceId);
        List<String> agentIds = links.match(spaceId, agent);
        if (agentIds != null) {
            if (agentIds.isEmpty()) return R.ok(new PageResult<>(new ArrayList<>(), 0, pg, sz));
            w.apply("EXISTS (SELECT 1 FROM agent_run r WHERE r.turn_id = eval_annotation.turn_id AND r.agent_id IN (" + braces(agentIds.size()) + "))", agentIds.toArray());
        }
        w.orderByDesc(EvalAnnotation::getId);
        Page<EvalAnnotation> p = annMapper.selectPage(new Page<EvalAnnotation>(pg, sz), w);

        Map<Long, Set<String>> byTurn = links.byTurn(spaceId, p.getRecords().stream().map(EvalAnnotation::getTurnId).toList());
        Map<Long, ChatTurn> turns = turnBriefs(p.getRecords().stream().map(EvalAnnotation::getTurnId).toList());
        Map<Long, EvalResult> results = resultBriefs(p.getRecords().stream().map(EvalAnnotation::getEvalResultId).toList());
        Map<Long, ObjectNode> users = new HashMap<>();
        List<ObjectNode> records = new ArrayList<>();
        for (EvalAnnotation a : p.getRecords()) {
            ObjectNode o = (ObjectNode) Json.tree(a);
            ChatTurn t = turns.get(a.getTurnId());
            if (t == null) {
                o.putNull("turn");
            } else {
                ObjectNode tn = Json.obj();
                tn.put("id", t.getId());
                tn.put("question", t.getQuestion());
                tn.put("intent", t.getIntent());
                tn.put("answer", cut(t.getAnswer(), 400));
                tn.put("sessionId", t.getSessionId());
                o.set("turn", tn);
            }
            EvalResult r = a.getEvalResultId() == null ? null : results.get(a.getEvalResultId());
            if (r == null || r.getScore() == null) o.putNull("evalScore");
            else o.put("evalScore", r.getScore());
            if (r == null || r.getPassed() == null) o.putNull("evalPassed");
            else o.put("evalPassed", r.getPassed());
            o.put("evalSummary", r == null ? null : cut(r.getSummary(), 400));
            o.set("annotator", users.computeIfAbsent(a.getAnnotatorId(), spaceService::userBrief));
            o.set("agents", AgentLinkService.brief(byTurn.get(a.getTurnId()), agents));
            records.add(o);
        }
        return R.ok(new PageResult<>(records, p.getTotal(), p.getCurrent(), p.getSize()));
    }

    /**
     * 待打标列表。source=eval：还没有人工标注的模型评测结果（EvalResult）；
     * source=turn：还没有标注的成功问数回合 {id, question, intent, answer, createdAt, sessionId}。
     * q：问题模糊搜索（按空格分词，每个词都要出现）；agent：Agent 模糊搜索（名称、标识或类型，只看这些 Agent 参与过的记录）；
     * sampleId：只看某个抽样批次。每条记录带 agents:[{id,name,kind}]（参与过这一轮的 Agent）。
     */
    @GetMapping("/candidates")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<PageResult<Object>> candidates(@RequestParam(defaultValue = "turn") String source,
                                            @RequestParam(defaultValue = "") String q,
                                            @RequestParam(defaultValue = "") String agent,
                                            @RequestParam(required = false) Long sampleId,
                                            @RequestParam(defaultValue = "1") long page,
                                            @RequestParam(defaultValue = "20") long size) {
        String spaceId = UserContext.spaceId();
        long pg = Math.max(1, page), sz = Math.max(1, Math.min(size, 200));
        Map<String, Agent> agents = links.agents(spaceId);
        List<String> agentIds = links.match(spaceId, agent);
        List<Long> picked = null;
        if (sampleId != null) {
            var s = samples.own(spaceId, sampleId);
            BizException.check(AnnotationSampleService.source(source).equals(s.getSource()), "这个抽样批次是从「" + ("eval".equals(s.getSource()) ? "基于模型评测" : "直接基于回合") + "」里抽的");
            picked = AnnotationSampleService.items(s);
        }
        if ((agentIds != null && agentIds.isEmpty()) || (picked != null && picked.isEmpty())) {
            return R.ok(new PageResult<>(new ArrayList<Object>(), 0, pg, sz));
        }
        List<String> words = AgentLinkService.words(q);
        String agentIn = agentIds == null ? null : braces(agentIds.size());
        if ("eval".equals(source)) {
            LambdaQueryWrapper<EvalResult> w = new LambdaQueryWrapper<EvalResult>()
                    .eq(EvalResult::getSpaceId, spaceId).eq(EvalResult::getStatus, "success").isNotNull(EvalResult::getTurnId)
                    .apply("NOT EXISTS (SELECT 1 FROM eval_annotation a WHERE a.eval_result_id = eval_result.id)");
            for (String word : words) w.like(EvalResult::getQuestion, word);
            if (agentIn != null) w.apply("EXISTS (SELECT 1 FROM agent_run r WHERE r.turn_id = eval_result.turn_id AND r.agent_id IN (" + agentIn + "))", agentIds.toArray());
            if (picked != null) w.in(EvalResult::getId, picked);
            w.orderByDesc(EvalResult::getId);
            Page<EvalResult> p = resultMapper.selectPage(new Page<EvalResult>(pg, sz), w);
            Map<Long, Set<String>> byTurn = links.byTurn(spaceId, p.getRecords().stream().map(EvalResult::getTurnId).toList());
            List<Object> records = new ArrayList<>();
            for (EvalResult r : p.getRecords()) {
                ObjectNode o = (ObjectNode) Json.tree(r);
                o.set("agents", AgentLinkService.brief(byTurn.get(r.getTurnId()), agents));
                records.add(o);
            }
            return R.ok(new PageResult<>(records, p.getTotal(), p.getCurrent(), p.getSize()));
        }
        LambdaQueryWrapper<ChatTurn> w = new LambdaQueryWrapper<ChatTurn>()
                .select(ChatTurn::getId, ChatTurn::getSessionId, ChatTurn::getQuestion, ChatTurn::getIntent,
                        ChatTurn::getAnswer, ChatTurn::getCreatedAt)
                .eq(ChatTurn::getSpaceId, spaceId).eq(ChatTurn::getStatus, "success").in(ChatTurn::getIntent, BI_INTENTS)
                .apply("NOT EXISTS (SELECT 1 FROM eval_annotation a WHERE a.turn_id = chat_turn.id)")
                .apply("session_id NOT IN (SELECT id FROM chat_session WHERE space_id = {0} AND source IN ('eval','rsi'))", spaceId);
        // 问题模糊搜索：原问题或改写后的问题里出现每个词
        for (String word : words) w.and(x -> x.like(ChatTurn::getQuestion, word).or().like(ChatTurn::getRewritten, word));
        if (agentIn != null) w.apply("EXISTS (SELECT 1 FROM agent_run r WHERE r.turn_id = chat_turn.id AND r.agent_id IN (" + agentIn + "))", agentIds.toArray());
        if (picked != null) w.in(ChatTurn::getId, picked);
        w.orderByDesc(ChatTurn::getId);
        Page<ChatTurn> p = turnMapper.selectPage(new Page<ChatTurn>(pg, sz), w);
        Map<Long, Set<String>> byTurn = links.byTurn(spaceId, p.getRecords().stream().map(ChatTurn::getId).toList());
        List<Object> records = new ArrayList<>();
        for (ChatTurn t : p.getRecords()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.getId());
            m.put("question", t.getQuestion());
            m.put("intent", t.getIntent());
            m.put("answer", cut(t.getAnswer(), 1000));
            m.put("createdAt", t.getCreatedAt());
            m.put("sessionId", t.getSessionId());
            m.put("agents", AgentLinkService.brief(byTurn.get(t.getId()), agents));
            records.add(m);
        }
        return R.ok(new PageResult<>(records, p.getTotal(), p.getCurrent(), p.getSize()));
    }

    // ------------------------------------------------------------------ 抽样

    /** 空间里的 Agent（抽样时选 Agent 用）：[{id, name, kind, identifier}] */
    @GetMapping("/agents")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<List<ObjectNode>> agents() {
        List<ObjectNode> out = new ArrayList<>();
        for (Agent a : links.agents(UserContext.spaceId()).values()) {
            ObjectNode o = Json.obj();
            o.put("id", a.getId());
            o.put("name", a.getName());
            o.put("kind", a.getKind());
            o.put("identifier", a.getIdentifier());
            out.add(o);
        }
        return R.ok(out);
    }

    /** 抽样批次（最近 50 个）：[{id, name, source, agentId, agentName, days, percent, poolSize, total, done, createdAt, creator}] */
    @GetMapping("/samples")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<List<ObjectNode>> samples() {
        return R.ok(samples.list(UserContext.spaceId()));
    }

    /** 抽样前预览：符合条件、还没有人工标注的记录数，按比例会抽几条 */
    @GetMapping("/samples/preview")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<ObjectNode> previewSample(@RequestParam(defaultValue = "turn") String source,
                                       @RequestParam(defaultValue = "") String agentId,
                                       @RequestParam(defaultValue = "30") int days) {
        String spaceId = UserContext.spaceId();
        Agent a = samples.agent(spaceId, agentId);
        int pool = samples.pool(spaceId, AnnotationSampleService.source(source), a == null ? null : a.getId(), Math.max(0, Math.min(365, days))).size();
        ObjectNode o = Json.obj();
        o.put("pool", pool);
        o.put("capped", pool >= AnnotationSampleService.MAX_POOL);
        return R.ok(o);
    }

    /** 按比例随机抽一批。body: {source, agentId?, days, percent, limit, name?} */
    @PostMapping("/samples")
    @RequirePerm(Perm.EVAL_ANNOTATE)
    public R<ObjectNode> createSample(@RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        return R.ok(samples.view(samples.create(spaceId, UserContext.userId(), body), new HashMap<>()));
    }

    /** 删除抽样批次（只删这个批次，已经做的标注保留） */
    @DeleteMapping("/samples/{id}")
    @RequirePerm(Perm.EVAL_ANNOTATE)
    public R<Void> deleteSample(@PathVariable Long id) {
        samples.delete(UserContext.spaceId(), id);
        return R.ok();
    }

    /** MyBatis-Plus apply 的占位符：{0},{1},... */
    private static String braces(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(i == 0 ? "" : ",").append('{').append(i).append('}');
        return sb.toString();
    }

    // ------------------------------------------------------------------ 保存 / 删除

    @PostMapping
    @RequirePerm(Perm.EVAL_ANNOTATE)
    public R<EvalAnnotation> create(@RequestBody JsonNode body) {
        return R.ok(annotations.save(null, body));
    }

    @PutMapping("/{id}")
    @RequirePerm(Perm.EVAL_ANNOTATE)
    public R<EvalAnnotation> update(@PathVariable Long id, @RequestBody JsonNode body) {
        return R.ok(annotations.save(id, body));
    }

    @DeleteMapping("/{id}")
    @RequirePerm(Perm.EVAL_ANNOTATE)
    public R<Void> delete(@PathVariable Long id) {
        annMapper.deleteById(annotations.own(id).getId());
        return R.ok();
    }

    // ------------------------------------------------------------------ 导出 / 统计

    /** 导出人工审核表 CSV（UTF-8 BOM，Excel 可直接打开），最多 5000 条 */
    @GetMapping("/export")
    @RequirePerm(Perm.EVAL_VIEW)
    public ResponseEntity<byte[]> export(@RequestParam(required = false) String mode,
                                         @RequestParam(required = false) String label) {
        LambdaQueryWrapper<EvalAnnotation> w = new LambdaQueryWrapper<EvalAnnotation>().eq(EvalAnnotation::getSpaceId, UserContext.spaceId());
        if (mode != null && !mode.isBlank()) w.eq(EvalAnnotation::getMode, mode);
        if (label != null && !label.isBlank()) w.eq(EvalAnnotation::getLabel, label);
        List<EvalAnnotation> rows = annMapper.selectList(w.orderByDesc(EvalAnnotation::getId).last("limit 5000"));
        Map<Long, ChatTurn> turns = turnBriefs(rows.stream().map(EvalAnnotation::getTurnId).toList());
        Map<Long, EvalResult> results = resultBriefs(rows.stream().map(EvalAnnotation::getEvalResultId).toList());
        Map<Long, String> users = new HashMap<>();

        StringBuilder sb = new StringBuilder();
        sb.append(String.join(",", List.of("ID", "模式", "回合ID", "会话ID", "问题", "意图", "模型评分", "人工评分", "标签", "问题标签",
                "认可模型结论", "人工意见", "修正SQL", "修正回复", "片段标注", "标注人", "创建时间", "更新时间"))).append("\r\n");
        for (EvalAnnotation a : rows) {
            ChatTurn t = turns.get(a.getTurnId());
            EvalResult r = a.getEvalResultId() == null ? null : results.get(a.getEvalResultId());
            String annotator = users.computeIfAbsent(a.getAnnotatorId(), uid -> {
                ObjectNode u = spaceService.userBrief(uid);
                return u == null ? String.valueOf(uid) : u.path("displayName").asText(String.valueOf(uid));
            });
            List<String> cells = new ArrayList<>();
            cells.add(String.valueOf(a.getId()));
            cells.add("eval".equals(a.getMode()) ? "基于模型评测" : "直接打标");
            cells.add(String.valueOf(a.getTurnId()));
            cells.add(nz(a.getSessionId()));
            cells.add(t == null ? "" : nz(t.getQuestion()));
            cells.add(t == null ? "" : nz(t.getIntent()));
            cells.add(r == null || r.getScore() == null ? "" : r.getScore().toPlainString());
            cells.add(a.getScore() == null ? "" : String.valueOf(a.getScore()));
            cells.add(nz(a.getLabel()));
            cells.add(String.join("|", Json.strings(a.getTags())));
            cells.add(a.getAgreeWithModel() == null ? "" : (a.getAgreeWithModel() ? "是" : "否"));
            cells.add(nz(a.getComment()));
            cells.add(nz(a.getCorrectedSql()));
            cells.add(nz(a.getCorrectedReply()));
            cells.add(String.join("\n", AnnotationService.markLines(a.getMarks(), false)));
            cells.add(annotator);
            cells.add(a.getCreatedAt() == null ? "" : a.getCreatedAt().format(TS));
            cells.add(a.getUpdatedAt() == null ? "" : a.getUpdatedAt().format(TS));
            for (int i = 0; i < cells.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(csv(cells.get(i)));
            }
            sb.append("\r\n");
        }
        byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[body.length + 3];
        out[0] = (byte) 0xEF;
        out[1] = (byte) 0xBB;
        out[2] = (byte) 0xBF;
        System.arraycopy(body, 0, out, 3, body.length);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"annotations-" + LocalDate.now() + ".csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(out);
    }

    /** {total, byLabel:{good,acceptable,bad}, avgScore, agreeCount, judgedCount, agreeRate, evalModeCount, toMemoryCount, withMarksCount, markCount} */
    @GetMapping("/stats")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<Map<String, Object>> stats() {
        Map<String, Object> agg = jdbc.queryForMap(
                "SELECT COUNT(*) AS total, AVG(score) AS avg_score, "
                        + "SUM(CASE WHEN label = 'good' THEN 1 ELSE 0 END) AS good, "
                        + "SUM(CASE WHEN label = 'acceptable' THEN 1 ELSE 0 END) AS acceptable, "
                        + "SUM(CASE WHEN label = 'bad' THEN 1 ELSE 0 END) AS bad, "
                        + "SUM(CASE WHEN agree_with_model = 1 THEN 1 ELSE 0 END) AS agree, "
                        + "SUM(CASE WHEN agree_with_model IS NOT NULL THEN 1 ELSE 0 END) AS judged, "
                        + "SUM(CASE WHEN mode = 'eval' THEN 1 ELSE 0 END) AS eval_mode, "
                        + "SUM(CASE WHEN memory_doc_id IS NOT NULL THEN 1 ELSE 0 END) AS to_memory, "
                        + "SUM(CASE WHEN JSON_LENGTH(marks) > 0 THEN 1 ELSE 0 END) AS with_marks, "
                        + "COALESCE(SUM(JSON_LENGTH(marks)), 0) AS mark_count "
                        + "FROM eval_annotation WHERE space_id = ?", UserContext.spaceId());
        long judged = num(agg.get("judged"));
        long agree = num(agg.get("agree"));
        Map<String, Object> byLabel = new LinkedHashMap<>();
        byLabel.put("good", num(agg.get("good")));
        byLabel.put("acceptable", num(agg.get("acceptable")));
        byLabel.put("bad", num(agg.get("bad")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", num(agg.get("total")));
        out.put("byLabel", byLabel);
        out.put("avgScore", agg.get("avg_score") instanceof Number n ? Math.round(n.doubleValue() * 10) / 10.0 : null);
        out.put("agreeCount", agree);
        out.put("judgedCount", judged);
        out.put("agreeRate", judged == 0 ? null : Math.round(agree * 1000.0 / judged) / 10.0);
        out.put("evalModeCount", num(agg.get("eval_mode")));
        out.put("toMemoryCount", num(agg.get("to_memory")));
        out.put("withMarksCount", num(agg.get("with_marks")));
        out.put("markCount", num(agg.get("mark_count")));
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 辅助

    /** 批量取回合的简要信息（不含结构化结果） */
    private Map<Long, ChatTurn> turnBriefs(List<Long> ids) {
        Map<Long, ChatTurn> out = new HashMap<>();
        Set<Long> set = new HashSet<>();
        for (Long id : ids) if (id != null) set.add(id);
        if (set.isEmpty()) return out;
        List<ChatTurn> list = turnMapper.selectList(new LambdaQueryWrapper<ChatTurn>()
                .select(ChatTurn::getId, ChatTurn::getSessionId, ChatTurn::getQuestion, ChatTurn::getIntent, ChatTurn::getAnswer)
                .in(ChatTurn::getId, set));
        for (ChatTurn t : list) out.put(t.getId(), t);
        return out;
    }

    private Map<Long, EvalResult> resultBriefs(List<Long> ids) {
        Map<Long, EvalResult> out = new HashMap<>();
        Set<Long> set = new HashSet<>();
        for (Long id : ids) if (id != null) set.add(id);
        if (set.isEmpty()) return out;
        List<EvalResult> list = resultMapper.selectList(new LambdaQueryWrapper<EvalResult>()
                .select(EvalResult::getId, EvalResult::getScore, EvalResult::getPassed, EvalResult::getSummary)
                .in(EvalResult::getId, set));
        for (EvalResult r : list) out.put(r.getId(), r);
        return out;
    }

    private static String csv(String s) {
        String v = s == null ? "" : s;
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
