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
import com.get.entity.EvalEntities.EvalCase;
import com.get.entity.EvalEntities.EvalResult;
import com.get.entity.EvalEntities.EvalRun;
import com.get.entity.EvalEntities.EvalTask;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.EvalCaseMapper;
import com.get.mapper.Mappers.EvalResultMapper;
import com.get.mapper.Mappers.EvalRunMapper;
import com.get.mapper.Mappers.EvalTaskMapper;
import com.get.mapper.Mappers.ToolPluginMapper;
import com.get.service.AgentLinkService;
import com.get.service.AgentService;
import com.get.service.EvalService;
import com.get.service.McpService;
import lombok.RequiredArgsConstructor;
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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** 问数评测：评测任务、执行批次、评测结果、评测集（基准问题） */
@RestController
@RequestMapping("/api/evals")
@RequiredArgsConstructor
public class EvalController {
    private static final Set<String> INTENTS = Set.of("metric", "detail", "analysis", "chat");
    private static final Set<String> SQL_PURPOSES = Set.of("detail", "total", "trend");

    private final EvalService evalService;
    private final EvalTaskMapper taskMapper;
    private final EvalRunMapper runMapper;
    private final EvalResultMapper resultMapper;
    private final EvalCaseMapper caseMapper;
    private final ChatTurnMapper turnMapper;
    private final ToolPluginMapper pluginMapper;
    private final McpService mcpService;
    private final JdbcTemplate jdbc;
    private final AgentLinkService links;

    // ------------------------------------------------------------------ 评测任务

    /** [{...task, lastRun, running}] */
    @GetMapping("/tasks")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<List<ObjectNode>> tasks() {
        String spaceId = UserContext.spaceId();
        List<EvalTask> tasks = taskMapper.selectList(new LambdaQueryWrapper<EvalTask>()
                .eq(EvalTask::getSpaceId, spaceId).orderByDesc(EvalTask::getId));
        // 每个任务带上参与的 Agent：问数主 Agent（答题、评测打分），加上跑评测时审核过的扩展 Agent（列表上按 Agent 搜索用）
        Map<String, Agent> agents = links.agents(spaceId);
        Map<Long, Set<String>> byTask = links.byEvalTask(spaceId);
        String main = AgentLinkService.idOfKind(agents, AgentService.KIND_CHATBI);
        List<ObjectNode> out = new ArrayList<>();
        for (EvalTask t : tasks) {
            ObjectNode o = view(t);
            Set<String> ids = new LinkedHashSet<>();
            if (main != null) ids.add(main);
            ids.addAll(byTask.getOrDefault(t.getId(), Set.of()));
            o.set("agents", AgentLinkService.brief(ids, agents));
            out.add(o);
        }
        return R.ok(out);
    }

    @PostMapping("/tasks")
    @RequirePerm(Perm.EVAL_EDIT)
    public R<ObjectNode> createTask(@RequestBody JsonNode body) {
        return R.ok(view(evalService.saveTask(UserContext.spaceId(), null, body, UserContext.userId())));
    }

    @GetMapping("/tasks/{id}")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<ObjectNode> task(@PathVariable Long id) {
        return R.ok(view(evalService.getTask(UserContext.spaceId(), id)));
    }

    @PutMapping("/tasks/{id}")
    @RequirePerm(Perm.EVAL_EDIT)
    public R<ObjectNode> updateTask(@PathVariable Long id, @RequestBody JsonNode body) {
        return R.ok(view(evalService.saveTask(UserContext.spaceId(), id, body, UserContext.userId())));
    }

    @DeleteMapping("/tasks/{id}")
    @RequirePerm(Perm.EVAL_EDIT)
    public R<Void> deleteTask(@PathVariable Long id) {
        evalService.deleteTask(evalService.getTask(UserContext.spaceId(), id));
        return R.ok();
    }

    /** 手动触发一个批次（异步）→ {runId} */
    @PostMapping("/tasks/{id}/run")
    @RequirePerm(Perm.EVAL_EDIT)
    public R<Map<String, Object>> run(@PathVariable Long id) {
        EvalTask t = evalService.getTask(UserContext.spaceId(), id);
        Long runId = evalService.start(t.getId(), "manual", UserContext.userId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", runId);
        return R.ok(out);
    }

    @GetMapping("/tasks/{id}/runs")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<List<EvalRun>> runs(@PathVariable Long id) {
        EvalTask t = evalService.getTask(UserContext.spaceId(), id);
        return R.ok(runMapper.selectList(new LambdaQueryWrapper<EvalRun>()
                .eq(EvalRun::getTaskId, t.getId()).orderByDesc(EvalRun::getId).last("limit 50")));
    }

    // ------------------------------------------------------------------ 批次 / 结果

    @GetMapping("/runs/{id}")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<EvalRun> runDetail(@PathVariable Long id) {
        return R.ok(ownRun(id));
    }

    @PostMapping("/runs/{id}/stop")
    @RequirePerm(Perm.EVAL_EDIT)
    public R<Void> stop(@PathVariable Long id) {
        evalService.stop(ownRun(id).getId());
        return R.ok();
    }

    @GetMapping("/runs/{id}/results")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<PageResult<EvalResult>> results(@PathVariable Long id,
                                             @RequestParam(required = false) Boolean passed,
                                             @RequestParam(required = false) String status,
                                             @RequestParam(defaultValue = "1") long page,
                                             @RequestParam(defaultValue = "20") long size) {
        EvalRun run = ownRun(id);
        LambdaQueryWrapper<EvalResult> w = new LambdaQueryWrapper<EvalResult>().eq(EvalResult::getRunId, run.getId());
        if (passed != null) w.eq(EvalResult::getPassed, passed);
        if (status != null && !status.isBlank()) w.eq(EvalResult::getStatus, status);
        w.orderByAsc(EvalResult::getId);
        Page<EvalResult> p = resultMapper.selectPage(new Page<EvalResult>(Math.max(1, page), Math.max(1, Math.min(size, 200))), w);
        return R.ok(PageResult.of(p));
    }

    /** {result, turn, evalCase}：turn 为被评测的问数回合（含结构化结果） */
    @GetMapping("/results/{id}")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<Map<String, Object>> result(@PathVariable Long id) {
        String spaceId = UserContext.spaceId();
        EvalResult r = id == null ? null : resultMapper.selectById(id);
        if (r == null || !spaceId.equals(r.getSpaceId())) throw BizException.notFound("评测结果");
        ChatTurn turn = r.getTurnId() == null ? null : turnMapper.selectById(r.getTurnId());
        if (turn != null && !spaceId.equals(turn.getSpaceId())) turn = null;
        EvalCase ec = r.getCaseId() == null ? null : caseMapper.selectById(r.getCaseId());
        if (ec != null && !spaceId.equals(ec.getSpaceId())) ec = null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("result", r);
        out.put("turn", turn);
        out.put("evalCase", ec);
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 评测集

    @GetMapping("/cases")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<PageResult<EvalCase>> cases(@RequestParam(defaultValue = "") String q,
                                         @RequestParam(required = false) String tag,
                                         @RequestParam(required = false) Boolean enabled,
                                         @RequestParam(defaultValue = "1") long page,
                                         @RequestParam(defaultValue = "20") long size) {
        LambdaQueryWrapper<EvalCase> w = new LambdaQueryWrapper<EvalCase>().eq(EvalCase::getSpaceId, UserContext.spaceId());
        if (!q.isBlank()) w.like(EvalCase::getQuestion, q.trim());
        if (tag != null && !tag.isBlank()) w.apply("JSON_CONTAINS(tags, JSON_QUOTE({0}))", tag.trim());
        if (enabled != null) w.eq(EvalCase::getEnabled, enabled);
        w.orderByDesc(EvalCase::getId);
        Page<EvalCase> p = caseMapper.selectPage(new Page<EvalCase>(Math.max(1, page), Math.max(1, Math.min(size, 200))), w);
        return R.ok(PageResult.of(p));
    }

    /** 评测集里用到的全部标签 */
    @GetMapping("/cases/tags")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<List<String>> caseTags() {
        List<EvalCase> rows = caseMapper.selectList(new LambdaQueryWrapper<EvalCase>()
                .select(EvalCase::getId, EvalCase::getTags).eq(EvalCase::getSpaceId, UserContext.spaceId()));
        Set<String> tags = new TreeSet<>();
        for (EvalCase c : rows) {
            if (c != null) tags.addAll(Json.strings(c.getTags()));
        }
        return R.ok(new ArrayList<>(tags));
    }

    @PostMapping("/cases")
    @RequirePerm(Perm.EVAL_EDIT)
    public R<EvalCase> createCase(@RequestBody JsonNode body) {
        EvalCase c = new EvalCase();
        c.setSpaceId(UserContext.spaceId());
        c.setSource("manual");
        c.setEnabled(true);
        c.setTags(Json.arr());
        c.setCreatedBy(UserContext.userId());
        applyCase(c, body);
        caseMapper.insert(c);
        return R.ok(c);
    }

    @PutMapping("/cases/{id}")
    @RequirePerm(Perm.EVAL_EDIT)
    public R<EvalCase> updateCase(@PathVariable Long id, @RequestBody JsonNode body) {
        EvalCase c = ownCase(id);
        applyCase(c, body);
        caseMapper.updateById(c);
        return R.ok(c);
    }

    @DeleteMapping("/cases/{id}")
    @RequirePerm(Perm.EVAL_EDIT)
    public R<Void> deleteCase(@PathVariable Long id) {
        caseMapper.deleteById(ownCase(id).getId());
        return R.ok();
    }

    /** 把一个成功的问数回合变成评测集条目（它的 SQL 作为标准 SQL） */
    @PostMapping("/cases/from-turn")
    @RequirePerm(Perm.EVAL_EDIT)
    public R<EvalCase> caseFromTurn(@RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        BizException.check(body.hasNonNull("turnId"), "缺少 turnId");
        long turnId = body.get("turnId").asLong();
        ChatTurn t = turnMapper.selectById(turnId);
        if (t == null || !spaceId.equals(t.getSpaceId())) throw BizException.notFound("问数回合");
        BizException.check("success".equals(t.getStatus()), "只有执行成功的回合才能加入评测集");

        EvalCase exist = caseMapper.selectOne(new LambdaQueryWrapper<EvalCase>()
                .eq(EvalCase::getSpaceId, spaceId).eq(EvalCase::getSource, "turn")
                .eq(EvalCase::getSourceRef, String.valueOf(turnId)).last("limit 1"));
        if (exist != null) return R.ok(exist);

        String sql = null;
        String serverKey = "";
        JsonNode steps = t.getResult() == null ? null : t.getResult().path("sql_steps");
        if (steps != null && steps.isArray()) {
            JsonNode chosen = null;
            for (JsonNode s : steps) {
                if (SQL_PURPOSES.contains(s.path("purpose").asText("")) && !s.path("sql").asText("").isBlank()) {
                    chosen = s;
                    break;
                }
            }
            if (chosen == null) {
                for (JsonNode s : steps) {
                    if (!s.path("sql").asText("").isBlank()) {
                        chosen = s;
                        break;
                    }
                }
            }
            if (chosen != null) {
                sql = chosen.path("sql").asText();
                serverKey = chosen.path("server").asText("");
            }
        }
        ToolPlugin p = null;
        if (!serverKey.isBlank()) {
            p = pluginMapper.selectOne(new LambdaQueryWrapper<ToolPlugin>()
                    .eq(ToolPlugin::getSpaceId, spaceId).eq(ToolPlugin::getPluginKey, serverKey).last("limit 1"));
        }
        if (p == null) p = mcpService.defaultServer(spaceId);

        EvalCase c = new EvalCase();
        c.setSpaceId(spaceId);
        c.setQuestion(t.getRewritten() != null && !t.getRewritten().isBlank() ? t.getRewritten() : t.getQuestion());
        c.setExpectedIntent(t.getIntent() != null && INTENTS.contains(t.getIntent()) ? t.getIntent() : null);
        c.setExpectedSql(sql);
        c.setPluginId(p == null ? null : p.getId());
        c.setTags(Json.arr(Json.strings(body.get("tags"))));
        c.setSource("turn");
        c.setSourceRef(String.valueOf(turnId));
        c.setEnabled(true);
        c.setCreatedBy(UserContext.userId());
        caseMapper.insert(c);
        return R.ok(c);
    }

    // ------------------------------------------------------------------ 统计

    /** {taskCount, caseCount, enabledCaseCount, runCount, resultCount, avgScore, passCount, passRate} */
    @GetMapping("/stats")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<Map<String, Object>> stats() {
        String spaceId = UserContext.spaceId();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskCount", taskMapper.selectCount(new LambdaQueryWrapper<EvalTask>().eq(EvalTask::getSpaceId, spaceId)));
        out.put("caseCount", caseMapper.selectCount(new LambdaQueryWrapper<EvalCase>().eq(EvalCase::getSpaceId, spaceId)));
        out.put("enabledCaseCount", caseMapper.selectCount(new LambdaQueryWrapper<EvalCase>()
                .eq(EvalCase::getSpaceId, spaceId).eq(EvalCase::getEnabled, true)));
        out.put("runCount", runMapper.selectCount(new LambdaQueryWrapper<EvalRun>().eq(EvalRun::getSpaceId, spaceId)));
        Map<String, Object> agg = jdbc.queryForMap(
                "SELECT COUNT(*) AS total, AVG(score) AS avg_score, SUM(CASE WHEN passed = 1 THEN 1 ELSE 0 END) AS pass_count "
                        + "FROM eval_result WHERE space_id = ? AND status = 'success'", spaceId);
        long total = num(agg.get("total"));
        long pass = num(agg.get("pass_count"));
        out.put("resultCount", total);
        out.put("avgScore", agg.get("avg_score") instanceof Number n ? Math.round(n.doubleValue() * 10) / 10.0 : null);
        out.put("passCount", pass);
        out.put("passRate", total == 0 ? null : Math.round(pass * 1000.0 / total) / 10.0);
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 辅助

    private ObjectNode view(EvalTask t) {
        ObjectNode o = (ObjectNode) Json.tree(t);
        EvalRun last = runMapper.selectOne(new LambdaQueryWrapper<EvalRun>()
                .eq(EvalRun::getTaskId, t.getId()).orderByDesc(EvalRun::getId).last("limit 1"));
        if (last == null) o.putNull("lastRun");
        else o.set("lastRun", Json.tree(last));
        o.put("running", last != null && "running".equals(last.getStatus()));
        return o;
    }

    private EvalRun ownRun(Long id) {
        EvalRun r = id == null ? null : runMapper.selectById(id);
        if (r == null || !UserContext.spaceId().equals(r.getSpaceId())) throw BizException.notFound("评测批次");
        return r;
    }

    private EvalCase ownCase(Long id) {
        EvalCase c = id == null ? null : caseMapper.selectById(id);
        if (c == null || !UserContext.spaceId().equals(c.getSpaceId())) throw BizException.notFound("评测集条目");
        return c;
    }

    /** 把请求体写入评测集条目；没出现的字段保持原值 */
    private void applyCase(EvalCase c, JsonNode b) {
        BizException.check(b != null && b.isObject(), "请求体格式错误");
        if (b.has("question")) c.setQuestion(b.path("question").asText("").trim());
        BizException.check(c.getQuestion() != null && !c.getQuestion().isBlank(), "问题不能为空");
        if (b.has("expectedIntent")) {
            String intent = b.path("expectedIntent").asText("");
            c.setExpectedIntent(INTENTS.contains(intent) ? intent : null);
        }
        if (b.has("expectedSql")) c.setExpectedSql(blankToNull(b.path("expectedSql").asText("")));
        if (b.has("expectedNotes")) c.setExpectedNotes(blankToNull(b.path("expectedNotes").asText("")));
        if (b.has("pluginId")) {
            long pid = b.path("pluginId").asLong(0);
            if (pid > 0) c.setPluginId(mcpService.get(UserContext.spaceId(), pid).getId());
        }
        if (b.has("tags")) c.setTags(Json.arr(Json.strings(b.get("tags"))));
        if (b.hasNonNull("enabled")) c.setEnabled(b.get("enabled").asBoolean(true));
        if (c.getPluginId() == null && c.getExpectedSql() != null) {
            ToolPlugin p = mcpService.defaultServer(UserContext.spaceId());
            if (p != null) c.setPluginId(p.getId());
        }
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
