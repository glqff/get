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
import com.get.entity.ChatSession;
import com.get.entity.ChatTurn;
import com.get.entity.EvalEntities.EvalCase;
import com.get.entity.EvalEntities.EvalResult;
import com.get.entity.EvalEntities.EvalRun;
import com.get.entity.EvalEntities.EvalTask;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.entity.SpaceMember;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.EvalCaseMapper;
import com.get.mapper.Mappers.EvalResultMapper;
import com.get.mapper.Mappers.EvalRunMapper;
import com.get.mapper.Mappers.EvalTaskMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 问数评测：
 * - session 模式：用评测模型给已有的问数回合打分；
 * - benchmark 模式：用评测集重放（主 Agent 重新回答每个基准问题），再打分；有标准 SQL 时由执行器执行并比对结果。
 * 评测得分同时是 RSI 自迭代的目标函数（RsiService 调用 runSync）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EvalService {
    private static final List<String> DEFAULT_INTENTS = List.of("metric", "detail", "analysis");
    private static final Set<String> MODES = Set.of("session", "benchmark");
    private static final Set<String> TRIGGERS = Set.of("manual", "schedule");

    private final EvalTaskMapper taskMapper;
    private final EvalRunMapper runMapper;
    private final EvalResultMapper resultMapper;
    private final EvalCaseMapper caseMapper;
    private final ChatTurnMapper turnMapper;
    private final RunService runService;
    private final ModelService modelService;
    private final AgentService agentService;
    private final McpService mcpService;
    private final HarnessService harnessService;
    private final SpaceService spaceService;
    private final AuthInterceptor authInterceptor;
    private final UsageRecorder usageRecorder;
    private final ExecutorClient executor;

    private final ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "eval-run");
        t.setDaemon(true);
        return t;
    });
    /** 被要求停止的 eval_run id */
    private final Set<Long> stops = ConcurrentHashMap.newKeySet();
    /** benchmark 批次正在使用的会话：runId -> sessionId（停止时中断当前回合） */
    private final Map<Long, String> runSessions = new ConcurrentHashMap<>();

    private record Access(String role, Set<String> perms) {}

    private static final class Counter {
        int done;
        int failed;
        int pass;
        int scored;
        BigDecimal sum = BigDecimal.ZERO;
    }

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    /** 服务重启后，把上次没跑完的批次标记为失败，避免一直显示“执行中” */
    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        try {
            runMapper.update(null, new LambdaUpdateWrapper<EvalRun>().eq(EvalRun::getStatus, "running")
                    .set(EvalRun::getStatus, "failed").set(EvalRun::getError, "服务重启，评测中断")
                    .set(EvalRun::getFinishedAt, LocalDateTime.now()));
            resultMapper.update(null, new LambdaUpdateWrapper<EvalResult>().in(EvalResult::getStatus, "running", "pending")
                    .set(EvalResult::getStatus, "failed").set(EvalResult::getError, "服务重启，评测中断")
                    .set(EvalResult::getFinishedAt, LocalDateTime.now()));
        } catch (Exception e) {
            log.warn("recover eval runs failed: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 任务

    public EvalTask getTask(String spaceId, Long id) {
        EvalTask t = id == null ? null : taskMapper.selectById(id);
        if (t == null || !t.getSpaceId().equals(spaceId)) throw BizException.notFound("评测任务");
        return t;
    }

    /** 新建（id 为空）或更新评测任务；请求体里没出现的字段保持原值 */
    public EvalTask saveTask(String spaceId, Long id, JsonNode b, Long userId) {
        BizException.check(b != null && b.isObject(), "请求体格式错误");
        boolean create = id == null;
        EvalTask t = create ? new EvalTask() : getTask(spaceId, id);
        if (create) {
            t.setSpaceId(spaceId);
            t.setCreatorId(userId);
            t.setMode("session");
            t.setPassScore(60);
            t.setSkipEvaluated(true);
            t.setTriggerMode("manual");
            t.setEnabled(true);
        }
        if (b.hasNonNull("name")) t.setName(cut(b.get("name").asText("").trim(), 120));
        BizException.check(t.getName() != null && !t.getName().isBlank(), "任务名称不能为空");
        if (b.has("description")) t.setDescription(b.get("description").isNull() ? "" : cut(b.get("description").asText(""), 1000));
        if (b.hasNonNull("mode")) {
            String mode = b.get("mode").asText();
            BizException.check(MODES.contains(mode), "mode 只能是 session 或 benchmark");
            t.setMode(mode);
        }
        if (b.hasNonNull("judgeModelRef") && !b.get("judgeModelRef").asText("").isBlank()) {
            t.setJudgeModelRef(b.get("judgeModelRef").asText().trim());
        }
        if (t.getJudgeModelRef() == null || t.getJudgeModelRef().isBlank()) t.setJudgeModelRef(modelService.defaultRef(spaceId));
        BizException.check(t.getJudgeModelRef() != null, "请先在「空间配置 → 模型管理」添加模型，再选择评测模型");
        modelService.resolve(spaceId, t.getJudgeModelRef());
        if (b.has("filters")) t.setFilters(b.get("filters").isObject() ? b.get("filters") : Json.obj());
        if (t.getFilters() == null) t.setFilters(Json.obj());
        if (b.has("criteria")) {
            String c = b.get("criteria").isNull() ? "" : b.get("criteria").asText("");
            t.setCriteria(c.isBlank() ? null : c);
        }
        if (b.hasNonNull("passScore")) t.setPassScore(Math.max(0, Math.min(100, b.get("passScore").asInt(60))));
        if (b.hasNonNull("skipEvaluated")) t.setSkipEvaluated(b.get("skipEvaluated").asBoolean(true));
        if (b.hasNonNull("triggerMode")) {
            String tm = b.get("triggerMode").asText();
            BizException.check(TRIGGERS.contains(tm), "triggerMode 只能是 manual 或 schedule");
            t.setTriggerMode(tm);
        }
        if (b.has("cron")) t.setCron(b.get("cron").isNull() ? null : b.get("cron").asText("").trim());
        if (b.hasNonNull("enabled")) t.setEnabled(b.get("enabled").asBoolean(true));

        if ("schedule".equals(t.getTriggerMode())) {
            BizException.check(t.getCron() != null && !t.getCron().isBlank(), "定时评测需要填写 cron 表达式");
            t.setCron(normalizeCron(t.getCron()));
            LocalDateTime next = nextFire(t.getCron(), LocalDateTime.now());
            t.setNextFireAt(Boolean.TRUE.equals(t.getEnabled()) ? next : null);
        } else {
            t.setCron(null);
            t.setNextFireAt(null);
        }
        if (create) taskMapper.insert(t);
        else taskMapper.updateById(t);
        return t;
    }

    public void deleteTask(EvalTask t) {
        Long running = runMapper.selectCount(new LambdaQueryWrapper<EvalRun>()
                .eq(EvalRun::getTaskId, t.getId()).eq(EvalRun::getStatus, "running"));
        BizException.check(running == null || running == 0, "评测正在执行中，请先停止");
        resultMapper.delete(new LambdaQueryWrapper<EvalResult>().eq(EvalResult::getTaskId, t.getId()));
        runMapper.delete(new LambdaQueryWrapper<EvalRun>().eq(EvalRun::getTaskId, t.getId()));
        taskMapper.deleteById(t.getId());
    }

    /** 5 段 cron 自动补秒位，统一成 Spring 的 6 段格式 */
    static String normalizeCron(String cron) {
        String c = cron.trim().replaceAll("\\s+", " ");
        return c.split(" ").length == 5 ? "0 " + c : c;
    }

    static LocalDateTime nextFire(String cron, LocalDateTime from) {
        try {
            return CronExpression.parse(normalizeCron(cron)).next(from);
        } catch (IllegalArgumentException e) {
            throw new BizException("cron 表达式不合法：" + e.getMessage());
        }
    }

    /** 定时评测：每分钟扫描到期任务 */
    @Scheduled(fixedDelay = 60000, initialDelay = 45000)
    public void tick() {
        try {
            LocalDateTime now = LocalDateTime.now();
            List<EvalTask> due = taskMapper.selectList(new LambdaQueryWrapper<EvalTask>()
                    .eq(EvalTask::getTriggerMode, "schedule").eq(EvalTask::getEnabled, true)
                    .isNotNull(EvalTask::getNextFireAt).le(EvalTask::getNextFireAt, now));
            for (EvalTask t : due) {
                LocalDateTime next = null;
                try {
                    next = nextFire(t.getCron(), now);
                } catch (Exception e) {
                    log.warn("eval task {} has invalid cron '{}'", t.getId(), t.getCron());
                }
                taskMapper.update(null, new LambdaUpdateWrapper<EvalTask>().eq(EvalTask::getId, t.getId())
                        .set(EvalTask::getNextFireAt, next));
                try {
                    start(t.getId(), "schedule", t.getCreatorId());
                } catch (Exception e) {
                    log.warn("scheduled eval task {} not started: {}", t.getId(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("eval schedule tick failed: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 执行入口

    /** 异步执行一个批次，返回 runId */
    public Long start(Long taskId, String trigger, Long userId) {
        EvalTask task = taskMapper.selectById(taskId);
        if (task == null) throw BizException.notFound("评测任务");
        Long running = runMapper.selectCount(new LambdaQueryWrapper<EvalRun>()
                .eq(EvalRun::getTaskId, taskId).eq(EvalRun::getStatus, "running"));
        BizException.check(running == null || running == 0, "该评测任务正在执行中");
        modelService.resolve(task.getSpaceId(), task.getJudgeModelRef());
        EvalRun run = newRun(task, trigger, userId);
        pool.submit(() -> safeExecute(run, task, userId, null, null));
        return run.getId();
    }

    /**
     * 同步执行并返回完成后的批次（RSI 使用）。
     * @param options 透传给 RunService.askAndWait 的 options（如 memoryStatuses）
     * @param caseIds 非空时只跑这些评测集条目
     */
    public EvalRun runSync(EvalTask task, String trigger, Long userId, JsonNode options, List<Long> caseIds) {
        EvalRun run = newRun(task, trigger, userId);
        safeExecute(run, task, userId, options, caseIds);
        EvalRun done = runMapper.selectById(run.getId());
        return done == null ? run : done;
    }

    public void stop(Long runId) {
        EvalRun run = runId == null ? null : runMapper.selectById(runId);
        if (run == null || !"running".equals(run.getStatus())) return;
        stops.add(runId);
        String sid = runSessions.get(runId);
        if (sid != null) {
            try {
                runService.stop(sid);
            } catch (Exception e) {
                log.debug("stop eval session failed: {}", e.getMessage());
            }
        }
    }

    /** 停止某个任务下所有执行中的批次（RSI 停止时使用） */
    public void stopTask(Long taskId) {
        List<EvalRun> running = runMapper.selectList(new LambdaQueryWrapper<EvalRun>()
                .eq(EvalRun::getTaskId, taskId).eq(EvalRun::getStatus, "running"));
        for (EvalRun r : running) stop(r.getId());
    }

    private EvalRun newRun(EvalTask task, String trigger, Long userId) {
        EvalRun r = new EvalRun();
        r.setTaskId(task.getId());
        r.setSpaceId(task.getSpaceId());
        r.setTriggerType(trigger == null ? "manual" : trigger);
        r.setStatus("running");
        r.setTotal(0);
        r.setDone(0);
        r.setFailed(0);
        r.setPassCount(0);
        r.setCreatorId(userId);
        r.setStartedAt(LocalDateTime.now());
        runMapper.insert(r);
        return r;
    }

    private void safeExecute(EvalRun run, EvalTask task, Long userId, JsonNode options, List<Long> caseIds) {
        try {
            execute(run, task, userId, options, caseIds);
        } catch (Exception e) {
            log.warn("eval run {} failed", run.getId(), e);
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            runMapper.update(null, new LambdaUpdateWrapper<EvalRun>().eq(EvalRun::getId, run.getId())
                    .set(EvalRun::getStatus, "failed").set(EvalRun::getError, cut(msg, 2000))
                    .set(EvalRun::getFinishedAt, LocalDateTime.now()));
            taskMapper.update(null, new LambdaUpdateWrapper<EvalTask>().eq(EvalTask::getId, task.getId())
                    .set(EvalTask::getLastStatus, "failed").set(EvalTask::getLastRunAt, LocalDateTime.now()));
        } finally {
            stops.remove(run.getId());
            runSessions.remove(run.getId());
        }
    }

    // ------------------------------------------------------------------ 执行

    private void execute(EvalRun run, EvalTask task, Long userId, JsonNode options, List<Long> caseIds) {
        String spaceId = task.getSpaceId();
        ModelService.Resolved judge = modelService.resolve(spaceId, task.getJudgeModelRef());
        ObjectNode judgeSpec = modelService.toExecutorSpec(judge);
        String judgeRef = judge.ref();
        String agentId = agentService.main(spaceId).getId();
        int passScore = task.getPassScore() == null ? 60 : task.getPassScore();
        Counter c = new Counter();

        if ("benchmark".equals(task.getMode())) {
            List<EvalCase> cases = selectCases(task, caseIds);
            setTotal(run, cases.size());
            if (cases.isEmpty()) {
                finish(run, task, c, "评测集中没有符合条件的启用用例，请先在「评测集」里添加基准问题");
                return;
            }
            Access acc = access(spaceId, userId);
            ObjectNode harness = harnessService.payload(spaceId, userId, acc.role(), acc.perms());
            ObjectNode user = userNode(spaceId, userId, acc.role());
            ChatSession session = runService.createSession(spaceId, userId, cut("评测 · " + task.getName(), 120), "eval", "task:" + task.getId());
            runSessions.put(run.getId(), session.getId());
            ObjectNode opts = Json.obj();
            opts.put("skipReflect", true);
            if (options != null && options.isObject()) opts.setAll((ObjectNode) options);
            for (EvalCase ec : cases) {
                if (stops.contains(run.getId())) break;
                EvalResult res = evalCase(run, task, ec, session, opts, judgeSpec, judgeRef, agentId, harness, user, userId, passScore);
                tally(c, res);
                progress(run, c);
            }
            finish(run, task, c, null);
            return;
        }

        List<Long> turnIds = selectTurnIds(task);
        setTotal(run, turnIds.size());
        for (Long turnId : turnIds) {
            if (stops.contains(run.getId())) break;
            EvalResult res = evalTurn(run, task, turnId, judgeSpec, judgeRef, agentId, userId, passScore);
            tally(c, res);
            progress(run, c);
        }
        finish(run, task, c, null);
    }

    /** benchmark：主 Agent 重新回答基准问题，再交给评测模型打分 */
    private EvalResult evalCase(EvalRun run, EvalTask task, EvalCase ec, ChatSession session, ObjectNode opts,
                                ObjectNode judgeSpec, String judgeRef, String agentId, ObjectNode harness, ObjectNode user,
                                Long userId, int passScore) {
        EvalResult res = newResult(run, task, judgeRef);
        res.setCaseId(ec.getId());
        res.setSessionId(session.getId());
        res.setQuestion(cut(ec.getQuestion(), 4000));
        res.setIntent(ec.getExpectedIntent());
        resultMapper.insert(res);
        long t0 = System.currentTimeMillis();
        try {
            ChatTurn turn = runService.askAndWait(session, ec.getQuestion(), null, "eval", userId, opts, Duration.ofMinutes(10));
            if (turn != null && turn.getId() != null) {
                ChatTurn fresh = turnMapper.selectById(turn.getId());
                if (fresh != null) turn = fresh;
                res.setTurnId(turn.getId());
                if (turn.getIntent() != null) res.setIntent(turn.getIntent());
            }
            if (stops.contains(run.getId())) throw new BizException("评测已停止");
            if (turn == null || !"success".equals(turn.getStatus())) {
                String err = turn == null ? "问数没有返回结果"
                        : (turn.getError() == null || turn.getError().isBlank() ? "问数执行状态为 " + turn.getStatus() : turn.getError());
                agentFailed(res, err);
            } else {
                ObjectNode body = Json.obj();
                body.set("model", judgeSpec);
                if (notBlank(task.getCriteria())) body.put("criteria", task.getCriteria());
                body.put("pass_score", passScore);
                body.set("turn", runService.turnDigest(turn));
                ObjectNode expected = Json.obj();
                expected.put("intent", ec.getExpectedIntent());
                expected.put("sql", ec.getExpectedSql());
                expected.put("notes", ec.getExpectedNotes());
                body.set("expected", expected);
                if (notBlank(ec.getExpectedSql())) {
                    ToolPlugin p = serverFor(task.getSpaceId(), ec.getPluginId());
                    if (p != null) body.set("server", mcpService.executorSpec(p));
                }
                body.set("harness", harness);
                body.set("user", user);
                judge(res, body, passScore, task.getSpaceId(), agentId, userId, judgeRef);
            }
            res.setStatus("success");
        } catch (Exception e) {
            res.setStatus("failed");
            res.setError(cut(e.getMessage() == null ? e.toString() : e.getMessage(), 2000));
        }
        if (res.getDurationMs() == null || res.getDurationMs() == 0) res.setDurationMs(System.currentTimeMillis() - t0);
        res.setFinishedAt(LocalDateTime.now());
        resultMapper.updateById(res);
        return res;
    }

    /** session：直接评测已有的问数回合 */
    private EvalResult evalTurn(EvalRun run, EvalTask task, Long turnId, ObjectNode judgeSpec, String judgeRef,
                                String agentId, Long userId, int passScore) {
        EvalResult res = newResult(run, task, judgeRef);
        res.setTurnId(turnId);
        long t0 = System.currentTimeMillis();
        ChatTurn turn = turnMapper.selectById(turnId);
        if (turn != null) {
            res.setSessionId(turn.getSessionId());
            res.setQuestion(cut(turn.getQuestion(), 4000));
            res.setIntent(turn.getIntent());
        }
        resultMapper.insert(res);
        try {
            if (turn == null) throw new BizException("问数回合已被删除");
            ObjectNode body = Json.obj();
            body.set("model", judgeSpec);
            if (notBlank(task.getCriteria())) body.put("criteria", task.getCriteria());
            body.put("pass_score", passScore);
            body.set("turn", runService.turnDigest(turn));
            judge(res, body, passScore, task.getSpaceId(), agentId, userId, judgeRef);
            res.setStatus("success");
        } catch (Exception e) {
            res.setStatus("failed");
            res.setError(cut(e.getMessage() == null ? e.toString() : e.getMessage(), 2000));
        }
        if (res.getDurationMs() == null || res.getDurationMs() == 0) res.setDurationMs(System.currentTimeMillis() - t0);
        res.setFinishedAt(LocalDateTime.now());
        resultMapper.updateById(res);
        return res;
    }

    private EvalResult newResult(EvalRun run, EvalTask task, String judgeRef) {
        EvalResult res = new EvalResult();
        res.setSpaceId(task.getSpaceId());
        res.setTaskId(task.getId());
        res.setRunId(run.getId());
        res.setJudgeModelRef(judgeRef);
        res.setStatus("running");
        res.setJudgeInputTokens(0);
        res.setJudgeOutputTokens(0);
        res.setDurationMs(0L);
        res.setCreatedAt(LocalDateTime.now());
        return res;
    }

    /** 主 Agent 没能给出结果：不再调用评测模型，直接记 0 分 */
    private void agentFailed(EvalResult res, String err) {
        res.setScore(BigDecimal.ZERO.setScale(1));
        res.setPassed(false);
        res.setSummary("问数执行失败：" + cut(err, 1500));
        ArrayNode issues = Json.arr();
        issues.add(Json.obj().put("severity", "high").put("step", "execute").put("description", cut(err, 1500)));
        res.setIssues(issues);
        res.setDimensions(Json.arr());
        res.setSuggestions(Json.arr());
    }

    private void judge(EvalResult res, ObjectNode body, int passScore, String spaceId, String agentId, Long userId, String judgeRef) {
        long t0 = System.currentTimeMillis();
        JsonNode j = executor.post("/eval/judge", body, 300);
        long dur = System.currentTimeMillis() - t0;
        JsonNode usage = j.path("usage");
        res.setJudgeInputTokens(usage.path("input_tokens").asInt(0));
        res.setJudgeOutputTokens(usage.path("output_tokens").asInt(0));
        res.setDurationMs(j.path("duration_ms").asLong(dur));
        usageRecorder.record(spaceId, agentId, res.getSessionId(), res.getTurnId(), userId, "eval", "judge", judgeRef, usage, dur,
                "success", null, Json.obj().put("evalTaskId", res.getTaskId()).put("evalRunId", res.getRunId()));

        BigDecimal score = null;
        if (j.hasNonNull("score")) {
            try {
                score = new BigDecimal(j.get("score").asText("").trim()).setScale(1, RoundingMode.HALF_UP);
            } catch (NumberFormatException ignored) {
                // 交给下面统一报错
            }
        }
        if (score == null) throw new BizException("评测模型没有返回有效分数");
        if (score.compareTo(BigDecimal.ZERO) < 0) score = BigDecimal.ZERO.setScale(1);
        if (score.compareTo(BigDecimal.valueOf(100)) > 0) score = BigDecimal.valueOf(100).setScale(1);
        res.setScore(score);
        res.setPassed(score.compareTo(BigDecimal.valueOf(passScore)) >= 0);
        String match = j.path("result_match").asText("");
        res.setResultMatch(match.isBlank() ? null : cut(match, 16));
        res.setDimensions(j.path("dimensions").isArray() ? j.get("dimensions") : Json.arr());
        res.setSummary(j.path("summary").asText(null));
        res.setIssues(j.path("issues").isArray() ? j.get("issues") : Json.arr());
        res.setSuggestions(j.path("suggestions").isArray() ? j.get("suggestions") : Json.arr());
        res.setImprovedReply(j.path("improved_reply").asText(null));
    }

    private void tally(Counter c, EvalResult res) {
        c.done++;
        if (!"success".equals(res.getStatus())) {
            c.failed++;
            return;
        }
        if (res.getScore() != null) {
            c.sum = c.sum.add(res.getScore());
            c.scored++;
        }
        if (Boolean.TRUE.equals(res.getPassed())) c.pass++;
    }

    private static BigDecimal avg(Counter c) {
        return c.scored == 0 ? null : c.sum.divide(BigDecimal.valueOf(c.scored), 2, RoundingMode.HALF_UP);
    }

    private void setTotal(EvalRun run, int total) {
        run.setTotal(total);
        runMapper.update(null, new LambdaUpdateWrapper<EvalRun>().eq(EvalRun::getId, run.getId()).set(EvalRun::getTotal, total));
    }

    private void progress(EvalRun run, Counter c) {
        runMapper.update(null, new LambdaUpdateWrapper<EvalRun>().eq(EvalRun::getId, run.getId())
                .set(EvalRun::getDone, c.done).set(EvalRun::getFailed, c.failed)
                .set(EvalRun::getPassCount, c.pass).set(EvalRun::getAvgScore, avg(c)));
    }

    private void finish(EvalRun run, EvalTask task, Counter c, String error) {
        String status;
        if (stops.contains(run.getId())) status = "stopped";
        else if (error != null) status = "failed";
        else if (c.failed == 0) status = "success";
        else if (c.failed >= c.done) status = "failed";
        else status = "partial";
        runMapper.update(null, new LambdaUpdateWrapper<EvalRun>().eq(EvalRun::getId, run.getId())
                .set(EvalRun::getStatus, status).set(EvalRun::getDone, c.done).set(EvalRun::getFailed, c.failed)
                .set(EvalRun::getPassCount, c.pass).set(EvalRun::getAvgScore, avg(c))
                .set(EvalRun::getError, error).set(EvalRun::getFinishedAt, LocalDateTime.now()));
        taskMapper.update(null, new LambdaUpdateWrapper<EvalTask>().eq(EvalTask::getId, task.getId())
                .set(EvalTask::getLastStatus, status).set(EvalTask::getLastRunAt, LocalDateTime.now()));
    }

    // ------------------------------------------------------------------ 选取评测对象

    /** benchmark：启用的评测集条目，按 filters.caseTags（任一命中）/ filters.caseIds 过滤 */
    private List<EvalCase> selectCases(EvalTask task, List<Long> caseIds) {
        JsonNode f = task.getFilters() == null ? Json.obj() : task.getFilters();
        List<EvalCase> all = caseMapper.selectList(new LambdaQueryWrapper<EvalCase>()
                .eq(EvalCase::getSpaceId, task.getSpaceId()).eq(EvalCase::getEnabled, true).orderByAsc(EvalCase::getId));
        Set<Long> only = caseIds == null || caseIds.isEmpty() ? null : new HashSet<>(caseIds);
        Set<Long> filterIds = new HashSet<>();
        if (f.path("caseIds").isArray()) f.get("caseIds").forEach(n -> filterIds.add(n.asLong()));
        List<String> tags = Json.strings(f.get("caseTags"));
        List<EvalCase> out = new ArrayList<>();
        for (EvalCase ec : all) {
            if (only != null && !only.contains(ec.getId())) continue;
            if (!filterIds.isEmpty() && !filterIds.contains(ec.getId())) continue;
            if (!tags.isEmpty()) {
                List<String> own = Json.strings(ec.getTags());
                boolean hit = false;
                for (String t : tags) hit |= own.contains(t);
                if (!hit) continue;
            }
            if (ec.getQuestion() == null || ec.getQuestion().isBlank()) continue;
            out.add(ec);
            if (out.size() >= 500) break;
        }
        return out;
    }

    /** session：按 filters 选问数回合（只取 id，评测时再逐条加载完整回合） */
    private List<Long> selectTurnIds(EvalTask task) {
        JsonNode f = task.getFilters() == null ? Json.obj() : task.getFilters();
        String spaceId = task.getSpaceId();
        LambdaQueryWrapper<ChatTurn> w = new LambdaQueryWrapper<ChatTurn>()
                .select(ChatTurn::getId)
                .eq(ChatTurn::getSpaceId, spaceId).eq(ChatTurn::getStatus, "success");
        List<String> intents = Json.strings(f.get("intents"));
        w.in(ChatTurn::getIntent, intents.isEmpty() ? DEFAULT_INTENTS : intents);
        List<String> sessionIds = Json.strings(f.get("sessionIds"));
        if (!sessionIds.isEmpty()) {
            w.in(ChatTurn::getSessionId, sessionIds);
        } else {
            // 评测 / RSI 重放产生的回合不算真实用户问数
            w.apply("session_id NOT IN (SELECT id FROM chat_session WHERE space_id = {0} AND source IN ('eval','rsi'))", spaceId);
        }
        String timeMode = f.path("timeMode").asText("all");
        if ("range".equals(timeMode)) {
            LocalDateTime from = parseTime(f.path("from").asText(""), false);
            LocalDateTime to = parseTime(f.path("to").asText(""), true);
            if (from != null) w.ge(ChatTurn::getCreatedAt, from);
            if (to != null) w.le(ChatTurn::getCreatedAt, to);
        } else if ("recent".equals(timeMode)) {
            w.ge(ChatTurn::getCreatedAt, LocalDateTime.now().minusHours(Math.max(1, f.path("recentHours").asInt(24))));
        }
        String keyword = f.path("keyword").asText("");
        if (!keyword.isBlank()) w.like(ChatTurn::getQuestion, keyword.trim());
        w.orderByDesc(ChatTurn::getId).last("limit 200");
        List<Long> ids = new ArrayList<>();
        for (ChatTurn t : turnMapper.selectList(w)) {
            if (t != null && t.getId() != null) ids.add(t.getId());
        }
        if (Boolean.TRUE.equals(task.getSkipEvaluated()) && !ids.isEmpty()) {
            Set<Long> done = new HashSet<>();
            List<EvalResult> evaluated = resultMapper.selectList(new LambdaQueryWrapper<EvalResult>()
                    .select(EvalResult::getId, EvalResult::getTurnId)
                    .eq(EvalResult::getTaskId, task.getId()).eq(EvalResult::getStatus, "success")
                    .isNotNull(EvalResult::getTurnId));
            for (EvalResult r : evaluated) {
                if (r != null && r.getTurnId() != null) done.add(r.getTurnId());
            }
            ids.removeIf(done::contains);
        }
        return ids;
    }

    // ------------------------------------------------------------------ 辅助

    /** 异步线程里没有 UserContext：按成员角色重新计算权限；userId 为空按 owner 全权限 */
    private Access access(String spaceId, Long userId) {
        if (userId == null) return new Access("owner", Perm.ownerPerms());
        SpaceMember m = spaceService.member(spaceId, userId);
        if (m == null) return new Access("guest", Set.of());
        return new Access(m.getRoleCode(), authInterceptor.loadPerms(spaceId, m.getRoleCode()));
    }

    /** 执行器做行级过滤模板替换时用到的用户信息 */
    private ObjectNode userNode(String spaceId, Long userId, String role) {
        ObjectNode u = Json.obj();
        ObjectNode brief = userId == null ? null : spaceService.userBrief(userId);
        if (userId == null) u.putNull("id");
        else u.put("id", userId);
        u.put("username", brief == null ? "system" : brief.path("username").asText(""));
        u.put("display_name", brief == null ? "system" : brief.path("displayName").asText(""));
        u.put("role", role);
        u.set("attrs", userId == null ? Json.obj() : spaceService.memberAttrs(spaceId, userId));
        return u;
    }

    /** 评测集条目指定的数据源（不存在或已停用时退回默认数据源） */
    private ToolPlugin serverFor(String spaceId, Long pluginId) {
        if (pluginId != null) {
            try {
                ToolPlugin p = mcpService.get(spaceId, pluginId);
                if (Boolean.TRUE.equals(p.getEnabled())) return p;
            } catch (BizException ignored) {
                // 数据源已被删除
            }
        }
        return mcpService.defaultServer(spaceId);
    }

    /** 宽松解析时间：yyyy-MM-dd HH:mm:ss / yyyy-MM-ddTHH:mm:ss / yyyy-MM-dd HH:mm / yyyy-MM-dd */
    static LocalDateTime parseTime(String s, boolean endOfDay) {
        if (s == null || s.isBlank()) return null;
        String v = s.trim().replace('T', ' ');
        int dot = v.indexOf('.');
        if (dot > 0) v = v.substring(0, dot);
        if (v.endsWith("Z")) v = v.substring(0, v.length() - 1);
        try {
            if (v.length() == 10) {
                LocalDate d = LocalDate.parse(v);
                return endOfDay ? d.atTime(23, 59, 59) : d.atStartOfDay();
            }
            if (v.length() == 16) return LocalDateTime.parse(v, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
            return LocalDateTime.parse(v, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
