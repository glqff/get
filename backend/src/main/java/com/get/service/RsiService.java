package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.ChatTurn;
import com.get.entity.EvalEntities.EvalCase;
import com.get.entity.EvalEntities.EvalResult;
import com.get.entity.EvalEntities.EvalRun;
import com.get.entity.EvalEntities.EvalTask;
import com.get.entity.EvalEntities.RsiIteration;
import com.get.entity.EvalEntities.RsiRun;
import com.get.entity.EvalEntities.RsiSchedule;
import com.get.entity.OpsEntities.MemoryDoc;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.EvalCaseMapper;
import com.get.mapper.Mappers.EvalResultMapper;
import com.get.mapper.Mappers.EvalTaskMapper;
import com.get.mapper.Mappers.MemoryDocMapper;
import com.get.mapper.Mappers.RsiIterationMapper;
import com.get.mapper.Mappers.RsiRunMapper;
import com.get.mapper.Mappers.RsiScheduleMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * RSI（自迭代）：以 benchmark 评测得分为目标函数，让大模型记忆库自我改进。
 * 每一轮：取上一轮未通过的用例 → 记忆 Agent 提出候选记忆（status=candidate）→ 带候选重新评测
 * → 分数提升超过 0.5 才采纳（转 active），否则否决（rejected）。全程只动大模型记忆库，人工记忆库不受影响。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RsiService {
    private static final BigDecimal MIN_GAIN = new BigDecimal("0.5");
    private static final int MAX_FAILURES = 8;

    private final RsiRunMapper runMapper;
    private final RsiIterationMapper iterationMapper;
    private final RsiScheduleMapper scheduleMapper;
    private final EvalTaskMapper taskMapper;
    private final EvalResultMapper resultMapper;
    private final EvalCaseMapper caseMapper;
    private final ChatTurnMapper turnMapper;
    private final MemoryDocMapper docMapper;
    private final EvalService evalService;
    private final MemoryAgentService memoryAgentService;
    private final MemoryService memoryService;

    private final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "rsi-run");
        t.setDaemon(true);
        return t;
    });
    private final Set<Long> stops = ConcurrentHashMap.newKeySet();

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    /** 服务重启后，把上次没跑完的 RSI 标记为失败（遗留的候选记忆在下一次 RSI 开始时清理） */
    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        try {
            runMapper.update(null, new LambdaUpdateWrapper<RsiRun>().eq(RsiRun::getStatus, "running")
                    .set(RsiRun::getStatus, "failed").set(RsiRun::getError, "服务重启，自迭代中断")
                    .set(RsiRun::getFinishedAt, LocalDateTime.now()));
        } catch (Exception e) {
            log.warn("recover rsi runs failed: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 入口

    public RsiRun get(String spaceId, Long id) {
        RsiRun r = id == null ? null : runMapper.selectById(id);
        if (r == null || !r.getSpaceId().equals(spaceId)) throw BizException.notFound("RSI 任务");
        return r;
    }

    public List<RsiIteration> iterations(Long runId) {
        return iterationMapper.selectList(new LambdaQueryWrapper<RsiIteration>()
                .eq(RsiIteration::getRsiRunId, runId).orderByAsc(RsiIteration::getRoundNo).orderByAsc(RsiIteration::getId));
    }

    /** 创建并异步执行一次 RSI（手动发起） */
    public RsiRun start(String spaceId, String name, Long evalTaskId, Integer maxRounds, BigDecimal targetScore, Long userId) {
        return start(spaceId, name, evalTaskId, maxRounds, targetScore, userId, "manual");
    }

    /** trigger：manual 手动 / schedule 每日定时 */
    public RsiRun start(String spaceId, String name, Long evalTaskId, Integer maxRounds, BigDecimal targetScore, Long userId, String trigger) {
        EvalTask task = evalTaskId == null ? null : taskMapper.selectById(evalTaskId);
        if (task == null || !task.getSpaceId().equals(spaceId)) throw BizException.notFound("评测任务");
        BizException.check("benchmark".equals(task.getMode()), "RSI 需要选择 benchmark（评测集重放）模式的评测任务");
        Long running = runMapper.selectCount(new LambdaQueryWrapper<RsiRun>()
                .eq(RsiRun::getSpaceId, spaceId).eq(RsiRun::getStatus, "running"));
        BizException.check(running == null || running == 0, "当前空间已有 RSI 在执行，请等待完成或先停止");

        RsiRun r = new RsiRun();
        r.setSpaceId(spaceId);
        r.setName(name == null || name.isBlank() ? "RSI · " + task.getName() : cut(name.trim(), 120));
        r.setTriggerType("schedule".equals(trigger) ? "schedule" : "manual");
        r.setEvalTaskId(task.getId());
        r.setStoreId(memoryService.defaultStore(spaceId, MemoryService.KIND_LLM).getId());
        r.setStatus("running");
        r.setMaxRounds(Math.max(1, Math.min(8, maxRounds == null ? 3 : maxRounds)));
        if (targetScore != null) {
            r.setTargetScore(targetScore.max(BigDecimal.ZERO).min(BigDecimal.valueOf(100)).setScale(1, RoundingMode.HALF_UP));
        }
        r.setRoundsDone(0);
        r.setAcceptedCount(0);
        r.setCreatorId(userId);
        r.setStartedAt(LocalDateTime.now());
        runMapper.insert(r);
        Long runId = r.getId();
        pool.submit(() -> execute(runId, userId));
        return r;
    }

    // ------------------------------------------------------------------ 每日定时

    private static final Pattern HHMM = Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");

    /** 本空间的每日定时设置；没设置过时给默认值（未开启，每天 02:00，最多 3 轮） */
    public RsiSchedule schedule(String spaceId) {
        RsiSchedule s = scheduleMapper.selectById(spaceId);
        if (s != null) return s;
        s = new RsiSchedule();
        s.setSpaceId(spaceId);
        s.setEnabled(false);
        s.setRunTime("02:00");
        s.setMaxRounds(3);
        return s;
    }

    /** body：{enabled, runTime(HH:mm), evalTaskId, maxRounds(1-8), targetScore(0-100，可空)}；只改传了的字段 */
    public RsiSchedule saveSchedule(String spaceId, JsonNode b, Long userId) {
        BizException.check(b != null && b.isObject(), "请求体格式错误");
        boolean exists = scheduleMapper.selectById(spaceId) != null;
        RsiSchedule s = schedule(spaceId);
        if (b.has("enabled")) s.setEnabled(b.path("enabled").asBoolean(false));
        if (b.has("runTime")) {
            String t = b.path("runTime").asText("").trim();
            BizException.check(HHMM.matcher(t).matches(), "运行时间要写成 HH:mm，例如 02:00");
            s.setRunTime(t);
        }
        if (b.has("evalTaskId")) s.setEvalTaskId(b.path("evalTaskId").isNumber() ? b.get("evalTaskId").asLong() : null);
        if (b.has("maxRounds")) {
            int n = b.path("maxRounds").asInt(0);
            BizException.check(n >= 1 && n <= 8, "最大轮数需在 1 到 8 之间");
            s.setMaxRounds(n);
        }
        if (b.has("targetScore")) {
            String raw = b.get("targetScore").isNull() ? "" : b.get("targetScore").asText("").trim();
            if (raw.isEmpty()) {
                s.setTargetScore(null);
            } else {
                BigDecimal v;
                try {
                    v = new BigDecimal(raw);
                } catch (NumberFormatException e) {
                    throw new BizException("目标分必须是 0-100 的数字");
                }
                BizException.check(v.compareTo(BigDecimal.ZERO) >= 0 && v.compareTo(BigDecimal.valueOf(100)) <= 0, "目标分必须是 0-100 的数字");
                s.setTargetScore(v.setScale(1, RoundingMode.HALF_UP));
            }
        }
        if (Boolean.TRUE.equals(s.getEnabled())) {
            EvalTask task = s.getEvalTaskId() == null ? null : taskMapper.selectById(s.getEvalTaskId());
            BizException.check(task != null && task.getSpaceId().equals(spaceId), "请选择一个 benchmark（评测集重放）评测任务");
            BizException.check("benchmark".equals(task.getMode()), "RSI 需要选择 benchmark（评测集重放）模式的评测任务");
            s.setNextRunAt(nextRun(s.getRunTime(), LocalDateTime.now()));
        } else {
            s.setNextRunAt(null);
        }
        s.setUpdatedBy(userId);
        if (exists) scheduleMapper.updateById(s);
        else scheduleMapper.insert(s);
        return scheduleMapper.selectById(spaceId);
    }

    /** 下一次到点的时间：今天的这个时刻还没到就是今天，否则明天 */
    static LocalDateTime nextRun(String hhmm, LocalDateTime from) {
        LocalDateTime at = from.toLocalDate().atTime(LocalTime.parse(hhmm));
        return at.isAfter(from) ? at : at.plusDays(1);
    }

    /**
     * 每分钟看一次哪些空间到点了，以最后设置定时的人的身份发起一次自迭代。
     * 上一次还没跑完就跳过当天（明天照常）；评测任务被删掉或改成了别的模式就停用定时。
     */
    @Scheduled(fixedDelay = 60000, initialDelay = 50000)
    public void tick() {
        try {
            LocalDateTime now = LocalDateTime.now();
            List<RsiSchedule> due = scheduleMapper.selectList(new LambdaQueryWrapper<RsiSchedule>()
                    .eq(RsiSchedule::getEnabled, true).isNotNull(RsiSchedule::getNextRunAt).le(RsiSchedule::getNextRunAt, now));
            for (RsiSchedule s : due) {
                EvalTask task = s.getEvalTaskId() == null ? null : taskMapper.selectById(s.getEvalTaskId());
                if (task == null || !task.getSpaceId().equals(s.getSpaceId()) || !"benchmark".equals(task.getMode())) {
                    scheduleMapper.update(null, new LambdaUpdateWrapper<RsiSchedule>().eq(RsiSchedule::getSpaceId, s.getSpaceId())
                            .set(RsiSchedule::getEnabled, false).set(RsiSchedule::getNextRunAt, null).set(RsiSchedule::getLastRunAt, now)
                            .set(RsiSchedule::getLastMessage, "评测任务已被删除，或不再是评测集重放模式，定时已停用"));
                    continue;
                }
                LocalDateTime next = nextRun(s.getRunTime(), now);
                String message;
                Long runId = s.getLastRunId();
                try {
                    RsiRun r = start(s.getSpaceId(), "每日自迭代 · " + now.toLocalDate(), task.getId(), s.getMaxRounds(), s.getTargetScore(),
                            s.getUpdatedBy(), "schedule");
                    runId = r.getId();
                    message = "已按时发起";
                } catch (BizException e) {
                    message = "没有发起：" + e.getMessage();
                }
                scheduleMapper.update(null, new LambdaUpdateWrapper<RsiSchedule>().eq(RsiSchedule::getSpaceId, s.getSpaceId())
                        .set(RsiSchedule::getNextRunAt, next).set(RsiSchedule::getLastRunAt, now)
                        .set(RsiSchedule::getLastRunId, runId).set(RsiSchedule::getLastMessage, message));
            }
        } catch (Exception e) {
            log.warn("rsi schedule tick failed: {}", e.getMessage());
        }
    }

    public void stop(RsiRun run) {
        if (!"running".equals(run.getStatus())) return;
        stops.add(run.getId());
        // 同时中断正在跑的评测批次
        evalService.stopTask(run.getEvalTaskId());
    }

    // ------------------------------------------------------------------ 主循环

    private void execute(Long runId, Long userId) {
        RsiRun run = runMapper.selectById(runId);
        if (run == null) return;
        List<Long> pending = new ArrayList<>();
        String pendingRef = null;
        String status = "success";
        String error = null;
        BigDecimal baseline = null;
        BigDecimal best = null;
        int rounds = 0, acceptedRounds = 0, acceptedDocs = 0;
        String endNote = null;
        try {
            EvalTask task = taskMapper.selectById(run.getEvalTaskId());
            if (task == null) throw new BizException("评测任务已被删除");
            String spaceId = run.getSpaceId();

            // 清理上次中断遗留的候选记忆，避免污染本次验证
            List<Long> leftovers = candidateIds(run.getStoreId());
            if (!leftovers.isEmpty()) memoryAgentService.reject(leftovers, "rsi:" + runId + ":cleanup");

            // ① 基线：只用已生效的记忆
            EvalRun base = evalService.runSync(task, "rsi", userId, options(false), null);
            if (stops.contains(runId)) throw new StopSignal();
            if (!usable(base)) throw new BizException("基线评测失败：" + (base.getError() == null ? "没有成功的评测结果" : base.getError()));
            baseline = score(base);
            best = baseline;
            Long lastEvalRunId = base.getId();
            runMapper.update(null, new LambdaUpdateWrapper<RsiRun>().eq(RsiRun::getId, runId)
                    .set(RsiRun::getBaselineScore, baseline).set(RsiRun::getBestScore, best));

            for (int round = 1; round <= run.getMaxRounds(); round++) {
                if (stops.contains(runId)) throw new StopSignal();
                if (run.getTargetScore() != null && best.compareTo(run.getTargetScore()) >= 0) {
                    endNote = "已达到目标分 " + run.getTargetScore().toPlainString();
                    break;
                }
                long t0 = System.currentTimeMillis();
                String ref = "rsi:" + runId + ":" + round;

                // ② 上一轮未通过的用例 → 失败摘要
                List<EvalResult> fails = resultMapper.selectList(new LambdaQueryWrapper<EvalResult>()
                        .eq(EvalResult::getRunId, lastEvalRunId)
                        .and(x -> x.eq(EvalResult::getPassed, false).or().eq(EvalResult::getStatus, "failed"))
                        .orderByAsc(EvalResult::getScore).orderByAsc(EvalResult::getId).last("limit " + MAX_FAILURES));
                if (fails.isEmpty()) {
                    endNote = "评测集全部通过，没有可改进的用例";
                    break;
                }
                ArrayNode failures = Json.arr();
                ArrayNode failureBrief = Json.arr();
                for (EvalResult r : fails) {
                    failures.add(failure(r));
                    ObjectNode b = Json.obj();
                    b.put("caseId", r.getCaseId());
                    b.put("question", cut(r.getQuestion(), 300));
                    if (r.getScore() == null) b.putNull("score");
                    else b.put("score", r.getScore());
                    b.put("summary", cut(r.getSummary() != null ? r.getSummary() : r.getError(), 500));
                    failureBrief.add(b);
                }

                // ③ 记忆 Agent 提出候选记忆（status=candidate，已入向量库）
                List<MemoryDoc> candidates = memoryAgentService.propose(spaceId, failures, ref, userId);
                if (candidates == null || candidates.isEmpty()) {
                    rounds = round;
                    saveIteration(runId, round, null, best, null, false, Json.arr(), failureBrief,
                            "记忆 Agent 没有提出候选改动", System.currentTimeMillis() - t0);
                    endNote = "记忆 Agent 没有提出新的候选记忆";
                    break;
                }
                ArrayNode proposals = Json.arr();
                for (MemoryDoc d : candidates) {
                    pending.add(d.getId());
                    ObjectNode p = Json.obj();
                    p.put("docId", d.getId());
                    p.put("title", d.getTitle());
                    p.put("category", d.getCategory());
                    p.put("content", cut(d.getContent(), 4000));
                    proposals.add(p);
                }
                pendingRef = ref;
                if (stops.contains(runId)) throw new StopSignal();

                // ④ 带候选记忆重新评测全部用例
                EvalRun after = evalService.runSync(task, "rsi", userId, options(true), null);
                BigDecimal scoreAfter = score(after);
                boolean accepted = !stops.contains(runId) && usable(after) && scoreAfter.compareTo(best.add(MIN_GAIN)) > 0;
                BigDecimal before = best;
                List<Long> ids = new ArrayList<>(pending);
                String note;
                if (accepted) {
                    memoryAgentService.accept(ids, ref);
                    best = scoreAfter;
                    lastEvalRunId = after.getId();
                    acceptedRounds++;
                    acceptedDocs += ids.size();
                    note = "分数 " + before.toPlainString() + " → " + scoreAfter.toPlainString() + "，采纳 " + ids.size() + " 条候选记忆";
                } else {
                    memoryAgentService.reject(ids, ref);
                    note = stops.contains(runId) ? "已停止，候选记忆未采纳"
                            : (!usable(after) ? "验证评测未完成（" + after.getStatus() + "），候选记忆未采纳"
                            : "分数 " + before.toPlainString() + " → " + scoreAfter.toPlainString() + "，提升不足 " + MIN_GAIN.toPlainString() + "，否决候选记忆");
                }
                pending.clear();
                pendingRef = null;
                rounds = round;
                saveIteration(runId, round, after.getId(), before, scoreAfter, accepted, proposals, failureBrief, note,
                        System.currentTimeMillis() - t0);
                runMapper.update(null, new LambdaUpdateWrapper<RsiRun>().eq(RsiRun::getId, runId)
                        .set(RsiRun::getRoundsDone, rounds).set(RsiRun::getBestScore, best).set(RsiRun::getAcceptedCount, acceptedDocs));
                if (stops.contains(runId)) throw new StopSignal();
            }
        } catch (StopSignal s) {
            status = "stopped";
        } catch (Exception e) {
            log.warn("rsi run {} failed", runId, e);
            status = "failed";
            error = cut(e.getMessage() == null ? e.toString() : e.getMessage(), 2000);
        } finally {
            if (!pending.isEmpty()) {
                try {
                    memoryAgentService.reject(new ArrayList<>(pending), pendingRef == null ? "rsi:" + runId + ":abort" : pendingRef);
                } catch (Exception e) {
                    log.warn("reject pending rsi candidates failed: {}", e.getMessage());
                }
            }
            String summary = baseline == null ? "未完成基线评测"
                    : "基线 " + baseline.toPlainString() + " → 最佳 " + best.toPlainString() + "，共 " + rounds + " 轮，采纳 "
                    + acceptedRounds + " 轮 " + acceptedDocs + " 条记忆";
            if (endNote != null) summary += "（" + endNote + "）";
            if ("stopped".equals(status)) summary += "（已手动停止）";
            try {
                runMapper.update(null, new LambdaUpdateWrapper<RsiRun>().eq(RsiRun::getId, runId)
                        .set(RsiRun::getStatus, status).set(RsiRun::getError, error).set(RsiRun::getSummary, summary)
                        .set(RsiRun::getRoundsDone, rounds).set(RsiRun::getAcceptedCount, acceptedDocs)
                        .set(RsiRun::getBaselineScore, baseline).set(RsiRun::getBestScore, best)
                        .set(RsiRun::getFinishedAt, LocalDateTime.now()));
            } catch (Exception e) {
                log.error("finalize rsi run {} failed", runId, e);
            }
            stops.remove(runId);
        }
    }

    /** 用户手动停止时用来跳出主循环 */
    private static final class StopSignal extends RuntimeException {
        StopSignal() {
            super("stopped", null, false, false);
        }
    }

    // ------------------------------------------------------------------ 辅助

    /** 透传给 RunService.askAndWait 的 options：是否让候选记忆参与检索；评测重放不触发记忆反思 */
    private static ObjectNode options(boolean withCandidates) {
        ObjectNode o = Json.obj();
        ArrayNode statuses = Json.arr();
        statuses.add("active");
        if (withCandidates) statuses.add("candidate");
        o.set("memoryStatuses", statuses);
        o.put("skipReflect", true);
        return o;
    }

    private static boolean usable(EvalRun r) {
        return r != null && ("success".equals(r.getStatus()) || "partial".equals(r.getStatus())) && r.getAvgScore() != null;
    }

    private static BigDecimal score(EvalRun r) {
        return r == null || r.getAvgScore() == null ? BigDecimal.ZERO.setScale(2) : r.getAvgScore().setScale(2, RoundingMode.HALF_UP);
    }

    private List<Long> candidateIds(String storeId) {
        List<Long> ids = new ArrayList<>();
        List<MemoryDoc> docs = docMapper.selectList(new LambdaQueryWrapper<MemoryDoc>()
                .select(MemoryDoc::getId).eq(MemoryDoc::getStoreId, storeId).eq(MemoryDoc::getStatus, "candidate"));
        for (MemoryDoc d : docs) {
            if (d != null && d.getId() != null) ids.add(d.getId());
        }
        return ids;
    }

    /** 一条失败用例：{case_id, question, expected_*, actual:{intent, sql, answer}, judge:{score, summary, issues, suggestions}} */
    private ObjectNode failure(EvalResult r) {
        ObjectNode f = Json.obj();
        f.put("case_id", r.getCaseId());
        f.put("question", r.getQuestion());
        EvalCase ec = r.getCaseId() == null ? null : caseMapper.selectById(r.getCaseId());
        f.put("expected_intent", ec == null ? null : ec.getExpectedIntent());
        f.put("expected_sql", ec == null ? null : ec.getExpectedSql());
        f.put("expected_notes", ec == null ? null : ec.getExpectedNotes());

        ChatTurn t = r.getTurnId() == null ? null : turnMapper.selectOne(new LambdaQueryWrapper<ChatTurn>()
                .select(ChatTurn::getId, ChatTurn::getIntent, ChatTurn::getSqlText, ChatTurn::getAnswer, ChatTurn::getError)
                .eq(ChatTurn::getId, r.getTurnId()));
        ObjectNode actual = Json.obj();
        actual.put("intent", t == null ? r.getIntent() : t.getIntent());
        actual.put("sql", t == null ? null : cut(t.getSqlText(), 6000));
        actual.put("answer", t == null ? null : cut(t.getAnswer(), 2000));
        if (t != null && t.getError() != null && !t.getError().isBlank()) actual.put("error", cut(t.getError(), 1000));
        f.set("actual", actual);

        ObjectNode judge = Json.obj();
        if (r.getScore() == null) judge.putNull("score");
        else judge.put("score", r.getScore());
        judge.put("summary", r.getSummary());
        JsonNode issues = r.getIssues();
        judge.set("issues", issues != null && issues.isArray() ? issues : Json.arr());
        JsonNode suggestions = r.getSuggestions();
        judge.set("suggestions", suggestions != null && suggestions.isArray() ? suggestions : Json.arr());
        if (r.getResultMatch() != null && !r.getResultMatch().isBlank()) judge.put("result_match", r.getResultMatch());
        if (r.getError() != null && !r.getError().isBlank()) judge.put("error", cut(r.getError(), 1000));
        f.set("judge", judge);
        return f;
    }

    private void saveIteration(Long runId, int round, Long evalRunId, BigDecimal before, BigDecimal after, boolean accepted,
                               ArrayNode proposals, ArrayNode failures, String note, long durationMs) {
        RsiIteration it = new RsiIteration();
        it.setRsiRunId(runId);
        it.setRoundNo(round);
        it.setEvalRunId(evalRunId);
        it.setScoreBefore(before);
        it.setScoreAfter(after);
        it.setAccepted(accepted);
        it.setProposals(proposals);
        it.setFailures(failures);
        it.setNote(note);
        long in = 0, out = 0;
        if (evalRunId != null) {
            List<EvalResult> rs = resultMapper.selectList(new LambdaQueryWrapper<EvalResult>()
                    .select(EvalResult::getId, EvalResult::getJudgeInputTokens, EvalResult::getJudgeOutputTokens)
                    .eq(EvalResult::getRunId, evalRunId));
            for (EvalResult r : rs) {
                if (r == null) continue;
                in += r.getJudgeInputTokens() == null ? 0 : r.getJudgeInputTokens();
                out += r.getJudgeOutputTokens() == null ? 0 : r.getJudgeOutputTokens();
            }
        }
        it.setInputTokens(in);
        it.setOutputTokens(out);
        it.setDurationMs(durationMs);
        it.setCreatedAt(LocalDateTime.now());
        iterationMapper.insert(it);
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
