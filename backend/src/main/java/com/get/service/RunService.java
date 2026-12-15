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
import com.get.config.AppProperties;
import com.get.entity.Agent;
import com.get.entity.AgentRun;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.ChatSession;
import com.get.entity.ChatTurn;
import com.get.entity.OpsEntities.FileInfo;
import com.get.entity.SessionEvent;
import com.get.entity.SpaceMember;
import com.get.entity.User;
import com.get.mapper.CoreMappers.UserMapper;
import com.get.mapper.Mappers.AgentRunMapper;
import com.get.mapper.Mappers.ChatSessionMapper;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.FileInfoMapper;
import com.get.mapper.Mappers.SessionEventMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 问数主 Agent 的执行编排：创建回合 → 组装执行器 payload（模型/MCP 数据源/Harness/记忆库/Skill）→ 调用执行器
 * → 事件逐条落库并实时推送 → 汇总 chat_turn / agent_run → 异步触发记忆 Agent。
 * 状态全部持久化在 MySQL，浏览器断开不影响执行，重新打开会话可完整回放。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RunService {
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ChatSessionMapper sessionMapper;
    private final ChatTurnMapper turnMapper;
    private final SessionEventMapper eventMapper;
    private final AgentRunMapper runMapper;
    private final FileInfoMapper fileMapper;
    private final UserMapper userMapper;
    private final AgentService agentService;
    private final ModelService modelService;
    private final McpService mcpService;
    private final HarnessService harnessService;
    private final MemoryService memoryService;
    private final MetricService metricService;
    private final SkillService skillService;
    private final SpaceService spaceService;
    private final AuthInterceptor authInterceptor;
    private final ExecutorClient executor;
    private final SessionHub hub;
    private final Storage storage;
    private final AppProperties props;
    private final ObjectProvider<MemoryAgentService> memoryAgent;

    private final ExecutorService pool = Executors.newFixedThreadPool(16, r -> {
        Thread t = new Thread(r, "chatbi-run");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, AtomicInteger> seqs = new ConcurrentHashMap<>();
    /** sessionId -> 正在执行的 runId */
    private final Map<String, Long> running = new ConcurrentHashMap<>();

    private record Started(ChatTurn turn, CompletableFuture<ChatTurn> future) {}

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    /** 服务重启后，把上次没跑完的回合标记为失败，避免页面一直显示「执行中」 */
    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        try {
            String msg = "服务重启，执行中断，请重新提问";
            LocalDateTime now = LocalDateTime.now();
            int n = turnMapper.update(null, new LambdaUpdateWrapper<ChatTurn>().eq(ChatTurn::getStatus, "running")
                    .set(ChatTurn::getStatus, "failed").set(ChatTurn::getError, msg).set(ChatTurn::getFinishedAt, now));
            runMapper.update(null, new LambdaUpdateWrapper<AgentRun>().eq(AgentRun::getStatus, "running")
                    .set(AgentRun::getStatus, "failed").set(AgentRun::getError, msg).set(AgentRun::getFinishedAt, now));
            sessionMapper.update(null, new LambdaUpdateWrapper<ChatSession>().eq(ChatSession::getStatus, "running")
                    .set(ChatSession::getStatus, "failed"));
            eventMapper.update(null, new LambdaUpdateWrapper<SessionEvent>().eq(SessionEvent::getStatus, "running")
                    .set(SessionEvent::getStatus, "error"));
            if (n > 0) log.info("marked {} interrupted turn(s) as failed", n);
        } catch (Exception e) {
            log.warn("recover running turns failed: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 会话

    public ChatSession createSession(String spaceId, Long userId, String title, String source, String sourceRef) {
        Agent agent = agentService.main(spaceId);
        ChatSession s = new ChatSession();
        s.setId(Json.uuid());
        s.setSpaceId(spaceId);
        s.setAgentId(agent.getId());
        s.setTitle(title == null || title.isBlank() ? "新会话" : truncate(title.trim(), 120));
        s.setSource(source == null ? "web" : source);
        s.setSourceRef(sourceRef);
        s.setStatus("idle");
        s.setModelRef(agent.getModelRef());
        s.setCreatorId(userId);
        s.setTurnCount(0);
        s.setInputTokens(0L);
        s.setOutputTokens(0L);
        s.setCacheRead(0L);
        s.setCacheWrite(0L);
        s.setLastEventAt(LocalDateTime.now());
        sessionMapper.insert(s);
        return s;
    }

    public boolean isRunning(String sessionId) {
        return running.containsKey(sessionId);
    }

    public void stop(String sessionId) {
        Long runId = running.get(sessionId);
        if (runId == null || runId < 0) return;
        try {
            executor.call("POST", "/runs/" + runId + "/cancel", null, 5);
        } catch (Exception e) {
            log.warn("cancel run {} failed: {}", runId, e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 提问

    /**
     * 提一个问题并异步执行，立即返回 running 状态的回合。
     * @param overrides 用户干预：{timeRange, filters, chartType}
     * @param options   {memoryStatuses:["active","candidate"], skipReflect:true}
     */
    public ChatTurn ask(ChatSession s, String question, JsonNode overrides, String trigger, Long userId, JsonNode options) {
        return start(s, question, overrides, trigger, userId, options).turn();
    }

    /** 同步执行（消息通道、评测、RSI 使用），返回执行完成后的回合 */
    public ChatTurn askAndWait(ChatSession s, String question, JsonNode overrides, String trigger, Long userId,
                               JsonNode options, Duration timeout) {
        Started st = start(s, question, overrides, trigger, userId, options);
        try {
            return st.future().get(timeout.toSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            stop(s.getId());
            try {
                return st.future().get(15, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                ChatTurn t = turnMapper.selectById(st.turn().getId());
                if (t != null && "running".equals(t.getStatus())) {
                    t.setStatus("failed");
                    t.setError("执行超时（" + timeout.toMinutes() + " 分钟）");
                    t.setFinishedAt(LocalDateTime.now());
                    turnMapper.updateById(t);
                }
                return t;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return turnMapper.selectById(st.turn().getId());
        } catch (Exception e) {
            log.warn("askAndWait failed", e);
            return turnMapper.selectById(st.turn().getId());
        }
    }

    private Started start(ChatSession s, String question, JsonNode overrides, String trigger, Long userId, JsonNode options) {
        BizException.check(question != null && !question.isBlank(), "问题不能为空");
        if (running.putIfAbsent(s.getId(), -1L) != null) throw new BizException("会话正在执行中，请等待完成或先停止");
        try {
            String q = question.trim();
            Agent agent = agentService.main(s.getSpaceId());
            ObjectNode payload = buildPayload(s, agent, q, overrides, trigger, userId, options);

            Integer lastSeq = turnMapper.selectList(new LambdaQueryWrapper<ChatTurn>().eq(ChatTurn::getSessionId, s.getId())
                    .orderByDesc(ChatTurn::getSeq).last("limit 1")).stream().map(ChatTurn::getSeq).findFirst().orElse(0);
            ChatTurn turn = new ChatTurn();
            turn.setSessionId(s.getId());
            turn.setSpaceId(s.getSpaceId());
            turn.setUserId(userId);
            turn.setAsker(askerOf(userId, options));
            turn.setSeq(lastSeq + 1);
            turn.setQuestion(q);
            turn.setStatus("running");
            turn.setOverrides(overrides == null || overrides.isNull() ? null : overrides);
            turn.setMemoryStatus("pending");
            turn.setDurationMs(0L);
            turn.setCreatedAt(LocalDateTime.now());
            turnMapper.insert(turn);

            AgentRun run = new AgentRun();
            run.setSpaceId(s.getSpaceId());
            run.setAgentId(agent.getId());
            run.setSessionId(s.getId());
            run.setTurnId(turn.getId());
            run.setUserId(userId);
            run.setTriggerType(trigger == null ? "web" : trigger);
            run.setPurpose("chat");
            run.setModelRef(payload.path("models").path(0).path("ref").asText(null));
            run.setStatus("running");
            run.setInputTokens(0L);
            run.setOutputTokens(0L);
            run.setCacheRead(0L);
            run.setCacheWrite(0L);
            run.setTurns(0);
            run.setToolCalls(0);
            run.setDurationMs(0L);
            run.setStartedAt(LocalDateTime.now());
            runMapper.insert(run);
            turn.setRunId(run.getId());
            turnMapper.update(null, new LambdaUpdateWrapper<ChatTurn>().eq(ChatTurn::getId, turn.getId()).set(ChatTurn::getRunId, run.getId()));
            running.put(s.getId(), run.getId());

            SessionEvent input = newEvent(s.getId(), turn.getId(), run.getId(), "input", null);
            input.setContent(q);
            save(input);

            if ("新会话".equals(s.getTitle())) s.setTitle(truncate(q.replaceAll("\\s+", " "), 60));
            s.setStatus("running");
            s.setLastEventAt(LocalDateTime.now());
            sessionMapper.update(null, new LambdaUpdateWrapper<ChatSession>().eq(ChatSession::getId, s.getId())
                    .set(ChatSession::getTitle, s.getTitle()).set(ChatSession::getStatus, "running")
                    .set(ChatSession::getLastEventAt, s.getLastEventAt()).setSql("turn_count = turn_count + 1"));
            hub.publish(s.getId(), "turn", turn);
            hub.publish(s.getId(), "session", sessionMapper.selectById(s.getId()));

            payload.put("run_id", run.getId());
            payload.put("turn_id", turn.getId());
            final long turnId = turn.getId(), runId = run.getId();
            final String sessionId = s.getId(), spaceId = s.getSpaceId();
            CompletableFuture<ChatTurn> f = CompletableFuture.supplyAsync(
                    () -> execute(sessionId, spaceId, turnId, runId, agent, payload, userId, options), pool);
            return new Started(turn, f);
        } catch (RuntimeException e) {
            running.remove(s.getId());
            throw e;
        }
    }

    private ObjectNode buildPayload(ChatSession s, Agent agent, String question, JsonNode overrides, String trigger,
                                    Long userId, JsonNode options) {
        String spaceId = s.getSpaceId();
        JsonNode cfg = agent.getConfig() == null ? Json.obj() : agent.getConfig();
        ObjectNode p = Json.obj();
        p.put("session_id", s.getId());
        p.put("space_id", spaceId);
        p.put("trigger", trigger == null ? "web" : trigger);
        p.put("question", question);
        p.set("overrides", overrides == null ? Json.M.nullNode() : overrides);
        p.set("history", buildHistory(s.getId(), cfg.path("historyTurns").asInt(6)));

        // 用户、角色与权限（消息通道等无登录用户的入口按访客处理：不能导出、敏感字段脱敏）
        ObjectNode user = Json.obj();
        String role = "guest";
        Set<String> perms = authInterceptor.guestPerms(spaceId);
        if (userId != null) {
            User u = userMapper.selectById(userId);
            SpaceMember m = spaceService.member(spaceId, userId);
            if (m != null) {
                role = m.getRoleCode();
                perms = authInterceptor.loadPerms(spaceId, role);
            }
            user.put("id", userId);
            user.put("username", u == null ? "" : u.getUsername());
            user.put("display_name", u == null ? "" : u.getDisplayName());
            user.set("attrs", m == null || m.getAttrs() == null ? Json.obj() : m.getAttrs());
        } else {
            user.put("id", 0);
            user.put("username", "channel");
            user.put("display_name", "消息通道用户");
            user.set("attrs", Json.obj());
        }
        user.put("role", role);
        p.set("user", user);

        String ref = s.getModelRef() != null && !s.getModelRef().isBlank() ? s.getModelRef() : agent.getModelRef();
        p.set("models", modelService.specs(spaceId, ref));
        p.set("agent", Json.obj().put("id", agent.getId()).set("config", cfg));
        p.set("reviewers", reviewerSpecs(spaceId, ref));

        ArrayNode servers = mcpService.executorSpecs(spaceId);
        BizException.check(servers.size() > 0, "还没有可用的数据源，请先在「数据源 · MCP」中添加并启用");
        p.set("servers", servers);
        p.set("tables", mcpService.tablesBrief(spaceId));

        ObjectNode memory = Json.obj();
        memory.set("user_store_ids", Json.arr(memoryService.storeIds(spaceId, MemoryService.KIND_USER)));
        memory.set("llm_store_ids", Json.arr(memoryService.storeIds(spaceId, MemoryService.KIND_LLM)));
        JsonNode statuses = options == null ? null : options.get("memoryStatuses");
        memory.set("statuses", statuses != null && statuses.isArray() && statuses.size() > 0 ? statuses : Json.arr().add("active"));
        p.set("memory", memory);

        p.set("skills", skillService.enabledForExecutor(spaceId));
        p.set("harness", harnessService.payload(spaceId, userId, role, perms));

        Path exportDir = storage.exportDir(spaceId, s.getId());
        try {
            Files.createDirectories(exportDir);
        } catch (Exception e) {
            throw new BizException("无法创建导出目录: " + e.getMessage());
        }
        p.set("options", Json.obj().put("preview_rows", 200).put("export_rows", 100000).put("export_dir", exportDir.toString()));

        ZoneId zone = ZoneId.of(props.getTimezone());
        p.put("today", LocalDate.now(zone).toString());
        p.put("now", LocalDateTime.now(zone).format(DT));
        p.put("timezone", props.getTimezone());
        p.put("timeout_seconds", 600);
        return p;
    }

    /** 最近 N 个成功回合的精简上下文，供意图识别做指代消解与追问 */
    private ArrayNode buildHistory(String sessionId, int n) {
        List<ChatTurn> turns = turnMapper.selectList(new LambdaQueryWrapper<ChatTurn>()
                .eq(ChatTurn::getSessionId, sessionId).eq(ChatTurn::getStatus, "success")
                .orderByDesc(ChatTurn::getSeq).last("limit " + Math.max(1, Math.min(n, 20))));
        ArrayNode h = Json.arr();
        for (int i = turns.size() - 1; i >= 0; i--) {
            ChatTurn t = turns.get(i);
            JsonNode r = t.getResult() == null ? Json.obj() : t.getResult();
            ObjectNode o = Json.obj();
            o.put("turn_id", t.getId());
            o.put("question", t.getQuestion());
            o.put("rewritten", t.getRewritten());
            o.put("intent", t.getIntent());
            o.put("answer", truncate(t.getAnswer(), 1200));
            ArrayNode metrics = Json.arr();
            for (JsonNode m : r.path("metrics")) metrics.add(Json.obj().put("code", m.path("code").asText("")).put("name", m.path("name").asText("")));
            o.set("metrics", metrics);
            o.set("time_range", r.path("time_range"));
            o.set("filters", r.path("filters"));
            ArrayNode sql = Json.arr();
            for (JsonNode st : r.path("sql_steps")) sql.add(truncate(st.path("sql").asText(""), 2000));
            o.set("sql", sql);
            h.add(o);
        }
        return h;
    }

    // ------------------------------------------------------------------ 执行

    /**
     * 已启用的扩展 Agent（审核 Agent）：随 payload 下发给执行器，各自用自己的模型，没单独指定就和这一轮的主 Agent 用同一个。
     * [{id, name, identifier, role, prompt, max_rounds, on_fail, effort, models:[...]}]
     */
    private ArrayNode reviewerSpecs(String spaceId, String mainRef) {
        ArrayNode out = Json.arr();
        for (Agent c : agentService.customEnabled(spaceId)) {
            JsonNode cc = c.getConfig();
            ObjectNode r = Json.obj();
            r.put("id", c.getId());
            r.put("name", c.getName());
            r.put("identifier", c.getIdentifier());
            r.put("role", cc.path("role").asText());
            r.put("prompt", cc.path("prompt").asText(""));
            r.put("max_rounds", cc.path("maxRounds").asInt(1));
            r.put("on_fail", cc.path("onFail").asText("continue"));
            r.put("effort", cc.path("effort").asText("medium"));
            String own = c.getModelRef() != null && !c.getModelRef().isBlank() ? c.getModelRef() : mainRef;
            try {
                r.set("models", modelService.specs(spaceId, own));
            } catch (Exception e) {
                // 它指定的模型被删了或停用了：不拦主链路，执行器会按「审核没有完成」处理（继续还是终止由它的设置决定）
                log.warn("reviewer {} has no usable model: {}", c.getIdentifier(), e.getMessage());
                r.set("models", Json.arr());
            }
            out.add(r);
        }
        return out;
    }

    /**
     * 扩展 Agent 这一轮的用量和审核结论，各记一条 agent_run（记在它自己名下，和主 Agent 的那条分开）。
     * usage: agentId -> [in, out, cacheRead, cacheWrite, 模型调用次数, 模型耗时]；reviews: agentId -> 执行器发来的 review 事件
     */
    private void saveReviewRuns(String spaceId, String sessionId, long turnId, Long userId, AgentRun main, String intent,
                                Map<String, long[]> usage, Map<String, String> models, Map<String, ObjectNode> reviews) {
        Set<String> ids = new LinkedHashSet<>(reviews.keySet());
        ids.addAll(usage.keySet());
        for (String id : ids) {
            try {
                Agent a = agentService.customById(spaceId, id);
                if (a == null) continue;
                long[] u = usage.getOrDefault(id, new long[6]);
                ObjectNode rv = reviews.get(id);
                boolean broken = rv == null || "error".equals(rv.path("verdict").asText());
                AgentRun r = new AgentRun();
                r.setSpaceId(spaceId);
                r.setAgentId(id);
                r.setSessionId(sessionId);
                r.setTurnId(turnId);
                r.setUserId(userId);
                r.setTriggerType(main == null ? "web" : main.getTriggerType());
                r.setPurpose(a.getConfig() == null ? "review" : a.getConfig().path("role").asText("review"));
                r.setModelRef(models.get(id));
                // 给出了结论（通过或打回）就算这次调用成功；结论本身在 detail 里
                r.setStatus(broken ? "failed" : "success");
                r.setError(rv == null ? "没有收到审核结论（本轮中途结束）" : rv.path("error").asText(null));
                r.setInputTokens(u[0]);
                r.setOutputTokens(u[1]);
                r.setCacheRead(u[2]);
                r.setCacheWrite(u[3]);
                r.setTurns((int) u[4]);
                r.setToolCalls(0);
                r.setDurationMs(u[5]);
                r.setIntent(intent);
                if (rv != null) {
                    ObjectNode d = Json.obj();
                    for (String k : List.of("verdict", "rounds", "rejected", "summary", "issues", "action")) if (rv.has(k)) d.set(k, rv.get(k));
                    r.setDetail(d);
                }
                try {
                    if (r.getModelRef() != null) r.setCost(modelService.cost(modelService.resolve(spaceId, r.getModelRef()), u[0], u[1], u[2]));
                } catch (Exception ignored) {
                    r.setCost(null);
                }
                LocalDateTime now = LocalDateTime.now();
                r.setStartedAt(now.minusNanos(Math.max(0, u[5]) * 1_000_000L));
                r.setFinishedAt(now);
                runMapper.insert(r);
            } catch (Exception e) {
                log.warn("save review run of agent {} failed: {}", id, e.getMessage());
            }
        }
    }

    private ChatTurn execute(String sessionId, String spaceId, long turnId, long runId, Agent agent, ObjectNode payload,
                             Long userId, JsonNode options) {
        long t0 = System.currentTimeMillis();
        Map<String, SessionEvent> stepEvents = new HashMap<>();
        Map<String, SessionEvent> toolEvents = new HashMap<>();
        Map<String, String> artifacts = new HashMap<>();      // 绝对路径 -> fileId
        Map<String, MetricDef> drafts = new HashMap<>();      // 指标名 -> 已登记的指标
        long[] usage = new long[4];                           // in, out, cacheRead, cacheWrite
        int[] counters = new int[2];                          // 模型调用次数, 工具调用次数
        String[] fin = {"failed", null, null};                // status, finalText, error
        ObjectNode[] result = {null};
        Map<String, long[]> extraUsage = new LinkedHashMap<>();    // 扩展 Agent id -> in, out, cacheRead, cacheWrite, 调用次数, 模型耗时
        Map<String, String> extraModels = new HashMap<>();         // 扩展 Agent id -> 实际用的模型
        Map<String, ObjectNode> reviews = new LinkedHashMap<>();   // 扩展 Agent id -> 审核结论

        try {
            executor.stream("/run", payload, ev -> {
                String type = ev.path("type").asText();
                switch (type) {
                    case "step" -> {
                        String key = ev.path("key").asText();
                        String st = ev.path("status").asText("running");
                        SessionEvent e = stepEvents.get(key);
                        if (e == null) {
                            e = newEvent(sessionId, turnId, runId, "step", key);
                            e.setContent(ev.path("title").asText(key));
                            e.setStatus(st);
                            e.setStartedAt(LocalDateTime.now());
                            if (ev.hasNonNull("detail")) e.setResult(truncate(Json.write(ev.get("detail")), 100_000));
                            e.setDurationMs(ev.path("duration_ms").asLong(0));
                            eventMapper.insert(e);
                            stepEvents.put(key, e);
                        } else {
                            e.setStatus(st);
                            if (ev.hasNonNull("title")) e.setContent(ev.get("title").asText());
                            if (ev.hasNonNull("detail")) e.setResult(truncate(Json.write(ev.get("detail")), 100_000));
                            if (ev.has("duration_ms")) e.setDurationMs(ev.path("duration_ms").asLong());
                            eventMapper.updateById(e);
                        }
                        hub.publish(sessionId, "event", e);
                    }
                    case "model" -> {
                        SessionEvent e = newEvent(sessionId, turnId, runId, "model", ev.path("name").asText());
                        e.setInputTokens(ev.path("input_tokens").asInt());
                        e.setOutputTokens(ev.path("output_tokens").asInt());
                        e.setDurationMs(ev.path("duration_ms").asLong());
                        e.setContent(Json.write(ev));
                        save(e);
                        String by = ev.path("agent_id").asText("");
                        if (!by.isEmpty() && !by.equals(agent.getId())) {
                            // 扩展 Agent（审核）的模型调用：用量记到它自己名下，不算进主 Agent 这一条
                            long[] u = extraUsage.computeIfAbsent(by, k -> new long[6]);
                            u[0] += ev.path("input_tokens").asLong();
                            u[1] += ev.path("output_tokens").asLong();
                            u[2] += ev.path("cache_read").asLong();
                            u[3] += ev.path("cache_write").asLong();
                            u[4]++;
                            u[5] += ev.path("duration_ms").asLong();
                            extraModels.putIfAbsent(by, ev.path("name").asText(null));
                            break;
                        }
                        usage[0] += ev.path("input_tokens").asLong();
                        usage[1] += ev.path("output_tokens").asLong();
                        usage[2] += ev.path("cache_read").asLong();
                        usage[3] += ev.path("cache_write").asLong();
                        counters[0]++;
                    }
                    case "review" -> {
                        if (ev.isObject() && !ev.path("agent_id").asText("").isEmpty()) reviews.put(ev.get("agent_id").asText(), (ObjectNode) ev);
                    }
                    case "tool_start" -> {
                        SessionEvent e = newEvent(sessionId, turnId, runId, "tool", ev.path("name").asText());
                        e.setContent(ev.has("args") ? Json.write(ev.get("args")) : "{}");
                        e.setStatus("running");
                        e.setStartedAt(LocalDateTime.now());
                        save(e);
                        toolEvents.put(ev.path("call_id").asText(), e);
                        counters[1]++;
                    }
                    case "tool_end" -> {
                        SessionEvent e = toolEvents.get(ev.path("call_id").asText());
                        if (e == null) {
                            e = newEvent(sessionId, turnId, runId, "tool", ev.path("name").asText());
                            e.setContent("{}");
                            eventMapper.insert(e);
                        }
                        e.setResult(truncate(ev.path("result").asText(), 100_000));
                        e.setStatus(ev.path("status").asText("ok"));
                        e.setDurationMs(ev.path("duration_ms").asLong());
                        eventMapper.updateById(e);
                        hub.publish(sessionId, "event", e);
                    }
                    case "delta" -> hub.publish(sessionId, "delta", Json.obj().put("turnId", turnId)
                            .put("block", ev.path("block").asText("answer")).put("text", ev.path("text").asText("")));
                    case "metric_draft" -> {
                        // 开启了「按提问频次自动解析」时不立刻登记：口径留在回合结果里，第二天按提问人数 / 次数统一解析（MetricAutoParseService）
                        if (metricService.autoParseEnabled(spaceId)) break;
                        JsonNode m = ev.path("metric");
                        Long pluginId = m.path("plugin_id").isNumber() ? m.path("plugin_id").asLong() : null;
                        MetricDef saved = metricService.registerDraft(spaceId, m, "ai_generated", userId, pluginId);
                        if (saved != null) drafts.put(m.path("name").asText(), saved);
                    }
                    case "artifact" -> {
                        String fileId = saveArtifact(spaceId, sessionId, turnId, userId, ev);
                        if (fileId != null) artifacts.put(ev.path("path").asText(), fileId);
                    }
                    case "result" -> {
                        if (ev.path("payload").isObject()) result[0] = (ObjectNode) ev.get("payload");
                    }
                    case "done" -> {
                        fin[0] = ev.path("status").asText("success");
                        fin[1] = ev.hasNonNull("final_text") ? ev.get("final_text").asText() : null;
                        fin[2] = ev.hasNonNull("error") ? ev.get("error").asText() : null;
                    }
                    default -> log.debug("unknown executor event {}", type);
                }
            });
        } catch (java.net.ConnectException e) {
            fin[2] = "无法连接执行器，请确认 executor 服务已启动";
        } catch (Exception e) {
            log.warn("run {} failed", runId, e);
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            // 流式连接被对端关闭：通常是执行器重启或被杀掉
            boolean dropped = e instanceof java.io.IOException || "closed".equalsIgnoreCase(m) || m.contains("Connection reset") || m.contains("EOF");
            fin[2] = dropped ? "与执行器的连接中断（执行器可能重启了），请重新提问" : m;
        }
        if (!"success".equals(fin[0]) && !"stopped".equals(fin[0]) && fin[2] == null) fin[2] = "执行器未返回结果";

        // 没有正常结束的步骤 / 工具标记为中断
        for (SessionEvent e : stepEvents.values()) {
            if ("running".equals(e.getStatus())) {
                e.setStatus("success".equals(fin[0]) ? "ok" : "error");
                eventMapper.updateById(e);
                hub.publish(sessionId, "event", e);
            }
        }
        for (SessionEvent e : toolEvents.values()) {
            if ("running".equals(e.getStatus())) {
                e.setStatus("error");
                e.setResult("执行中断");
                eventMapper.updateById(e);
            }
        }
        if (fin[2] != null && !"success".equals(fin[0])) {
            SessionEvent e = newEvent(sessionId, turnId, runId, "error", null);
            e.setContent(fin[2]);
            e.setStatus("error");
            save(e);
        }

        long dur = System.currentTimeMillis() - t0;
        ChatTurn turn = turnMapper.selectById(turnId);
        if (turn == null) {
            // 执行期间会话被删除
            running.remove(sessionId);
            seqs.remove(sessionId);
            return null;
        }
        List<String> codes = new ArrayList<>();
        Set<String> skills = new LinkedHashSet<>();
        try {
            ObjectNode r = result[0];
            if (r != null) {
                patchResult(r, artifacts, drafts);
                for (JsonNode m : r.path("metrics")) if (!m.path("code").asText("").isBlank()) codes.add(m.path("code").asText());
                for (JsonNode sk : r.path("skills_used")) skills.add(sk.asText());
                StringBuilder sql = new StringBuilder();
                for (JsonNode st : r.path("sql_steps")) {
                    if (sql.length() > 0) sql.append("\n\n");
                    sql.append("-- ").append(st.path("title").asText(st.path("id").asText())).append("\n").append(st.path("sql").asText(""));
                }
                turn.setResult(r);
                turn.setRewritten(r.path("rewritten").asText(null));
                turn.setIntent(r.path("intent").asText(null));
                turn.setMetricCodes(Json.arr(codes));
                turn.setSqlText(sql.length() == 0 ? null : sql.toString());
                turn.setAnswer(r.path("answer").asText(fin[1]));
            } else if (fin[1] != null) {
                turn.setAnswer(fin[1]);
            }
            turn.setStatus(fin[0]);
            turn.setError(fin[2]);
            turn.setDurationMs(dur);
            turn.setFinishedAt(LocalDateTime.now());
            turnMapper.updateById(turn);

            if (turn.getAnswer() != null && !turn.getAnswer().isBlank()) {
                SessionEvent e = newEvent(sessionId, turnId, runId, "agent", null);
                e.setContent(truncate(turn.getAnswer(), 50_000));
                save(e);
            }

            AgentRun run = runMapper.selectById(runId);
            if (run != null) {
                run.setStatus(fin[0]);
                run.setInputTokens(usage[0]);
                run.setOutputTokens(usage[1]);
                run.setCacheRead(usage[2]);
                run.setCacheWrite(usage[3]);
                run.setTurns(counters[0]);
                run.setToolCalls(counters[1]);
                run.setDurationMs(dur);
                run.setError(fin[2]);
                run.setIntent(turn.getIntent());
                run.setSkillsUsed(Json.arr(skills));
                run.setFinishedAt(LocalDateTime.now());
                try {
                    run.setCost(modelService.cost(modelService.resolve(spaceId, run.getModelRef()), usage[0], usage[1], usage[2]));
                } catch (Exception ignored) {
                    run.setCost(null);
                }
                runMapper.updateById(run);
            }
            saveReviewRuns(spaceId, sessionId, turnId, userId, run, turn.getIntent(), extraUsage, extraModels, reviews);
            long[] extra = new long[4];
            for (long[] u : extraUsage.values()) for (int i = 0; i < 4; i++) extra[i] += u[i];
            ChatSession src = sessionMapper.selectById(sessionId);
            metricService.touch(spaceId, codes, src == null || MetricService.PEOPLE_SOURCES.contains(src.getSource()));
            if (!skills.isEmpty()) skillService.incrementCalls(spaceId, skills);

            String status = switch (fin[0]) {
                case "success" -> "completed";
                case "stopped" -> "stopped";
                default -> "failed";
            };
            // 只更新执行相关字段，避免覆盖执行期间用户对标题的修改
            sessionMapper.update(null, new LambdaUpdateWrapper<ChatSession>().eq(ChatSession::getId, sessionId)
                    .set(ChatSession::getStatus, status).set(ChatSession::getLastEventAt, LocalDateTime.now())
                    .setSql("input_tokens = IFNULL(input_tokens,0) + " + (usage[0] + extra[0]))
                    .setSql("output_tokens = IFNULL(output_tokens,0) + " + (usage[1] + extra[1]))
                    .setSql("cache_read = IFNULL(cache_read,0) + " + (usage[2] + extra[2]))
                    .setSql("cache_write = IFNULL(cache_write,0) + " + (usage[3] + extra[3])));
        } catch (Exception e) {
            log.error("finalize run {} failed", runId, e);
        } finally {
            running.remove(sessionId);
            seqs.remove(sessionId);
            hub.publish(sessionId, "turn", turn);
            ChatSession s = sessionMapper.selectById(sessionId);
            if (s != null) hub.publish(sessionId, "session", s);
        }

        // 记忆 Agent 与主链路分开：这里只投递一个异步任务，主链路不等待、不受其成败影响
        try {
            boolean skip = options != null && options.path("skipReflect").asBoolean(false);
            boolean auto = agent.getConfig() == null || agent.getConfig().path("autoReflect").asBoolean(true);
            String intent = turn.getIntent() == null ? "" : turn.getIntent();
            if (!skip && auto && "success".equals(fin[0]) && Set.of("metric", "detail", "analysis").contains(intent)) {
                memoryAgent.getObject().reflectAsync(turnId);
            } else {
                turnMapper.update(null, new LambdaUpdateWrapper<ChatTurn>().eq(ChatTurn::getId, turnId).set(ChatTurn::getMemoryStatus, "skipped"));
            }
        } catch (Exception e) {
            log.warn("schedule memory reflect failed: {}", e.getMessage());
        }
        return turn;
    }

    /** 回填：CSV 的 path -> file_id；AI 新生成的指标补上落库后的 id / code */
    private void patchResult(ObjectNode r, Map<String, String> artifacts, Map<String, MetricDef> drafts) {
        JsonNode csv = r.path("table").path("csv");
        if (csv.isObject()) {
            String fileId = artifacts.get(csv.path("path").asText(""));
            if (fileId != null) ((ObjectNode) csv).put("file_id", fileId);
            ((ObjectNode) csv).remove("path");
        }
        for (JsonNode m : r.path("metrics")) {
            if (!m.isObject()) continue;
            MetricDef d = drafts.get(m.path("name").asText());
            if (d == null) continue;
            ObjectNode mo = (ObjectNode) m;
            mo.put("id", d.getId());
            mo.put("code", d.getCode());
            mo.put("source", d.getSource());
        }
    }

    private String saveArtifact(String spaceId, String sessionId, long turnId, Long userId, JsonNode ev) {
        try {
            Path src = Path.of(ev.path("path").asText()).toAbsolutePath().normalize();
            if (!src.startsWith(storage.root()) || !Files.isRegularFile(src)) return null;
            String name = ev.path("name").asText(src.getFileName().toString());
            FileInfo f = new FileInfo();
            f.setId(Json.uuid());
            f.setSpaceId(spaceId);
            f.setName(name);
            f.setFileName(src.getFileName().toString());
            f.setCategory("artifact");
            f.setSource("agent");
            f.setSize(Files.size(src));
            f.setMimeType(ev.hasNonNull("mime") ? ev.get("mime").asText() : Storage.guessMime(name));
            f.setDirPath(storage.rel(src.getParent()));
            f.setStoragePath(storage.rel(src));
            f.setSessionId(sessionId);
            f.setTurnId(turnId);
            f.setMetadata(Json.obj().put("rows", ev.path("rows").asLong()));
            f.setUploaderId(userId);
            fileMapper.insert(f);
            return f.getId();
        } catch (Exception e) {
            log.warn("save artifact failed: {}", e.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------ 上下文总结

    /** 基于当前会话上下文生成总结，写成一条 intent=summary 的回合 */
    public ChatTurn summarize(ChatSession s, Long userId) {
        if (running.putIfAbsent(s.getId(), -1L) != null) throw new BizException("会话正在执行中，请等待完成后再总结");
        try {
            List<ChatTurn> turns = turnMapper.selectList(new LambdaQueryWrapper<ChatTurn>()
                    .eq(ChatTurn::getSessionId, s.getId()).eq(ChatTurn::getStatus, "success")
                    .ne(ChatTurn::getIntent, "summary").orderByAsc(ChatTurn::getSeq));
            BizException.check(!turns.isEmpty(), "当前会话还没有可总结的问数结果");
            ArrayNode digests = Json.arr();
            int from = Math.max(0, turns.size() - 20);
            for (ChatTurn t : turns.subList(from, turns.size())) digests.add(turnDigest(t));

            Agent agent = agentService.main(s.getSpaceId());
            String ref = s.getModelRef() != null && !s.getModelRef().isBlank() ? s.getModelRef() : agent.getModelRef();
            ArrayNode models = modelService.specs(s.getSpaceId(), ref);
            ObjectNode body = Json.obj();
            body.set("models", models);
            body.set("turns", digests);
            body.put("title", s.getTitle());
            long t0 = System.currentTimeMillis();
            JsonNode resp = executor.post("/summary", body, 300);
            long dur = System.currentTimeMillis() - t0;

            String summary = resp.path("summary").asText("");
            ObjectNode result = Json.obj();
            result.put("version", 1);
            result.put("intent", "summary");
            result.put("question", "总结当前会话");
            result.put("title", resp.path("title").asText(s.getTitle()));
            result.put("answer", summary);
            result.put("turn_count", digests.size());
            result.set("usage", resp.path("usage"));

            ChatTurn turn = new ChatTurn();
            turn.setSessionId(s.getId());
            turn.setSpaceId(s.getSpaceId());
            turn.setUserId(userId);
            turn.setSeq(turns.get(turns.size() - 1).getSeq() + 1);
            turn.setQuestion("总结当前会话");
            turn.setIntent("summary");
            turn.setStatus("success");
            turn.setResult(result);
            turn.setAnswer(summary);
            turn.setMemoryStatus("skipped");
            turn.setDurationMs(dur);
            turn.setCreatedAt(LocalDateTime.now());
            turn.setFinishedAt(LocalDateTime.now());
            turnMapper.insert(turn);
            sessionMapper.update(null, new LambdaUpdateWrapper<ChatSession>().eq(ChatSession::getId, s.getId())
                    .set(ChatSession::getSummary, summary).set(ChatSession::getLastEventAt, LocalDateTime.now())
                    .setSql("turn_count = turn_count + 1"));
            hub.publish(s.getId(), "turn", turn);
            return turn;
        } finally {
            running.remove(s.getId());
        }
    }

    /**
     * 回合摘要，供评测 / 记忆 Agent / 总结使用：
     * {id, question, rewritten, intent, status, error, metrics, time_range, filters, sql_steps:[{id,purpose,sql,rows,explain}],
     *  result_digest:{kpis, charts(每个最多 30 个点), table(列 + 前 10 行 + total)}, answer, insights, rating, feedback}
     */
    public ObjectNode turnDigest(ChatTurn t) {
        JsonNode r = t.getResult() == null ? Json.obj() : t.getResult();
        ObjectNode d = Json.obj();
        d.put("id", t.getId());
        d.put("question", t.getQuestion());
        d.put("rewritten", t.getRewritten());
        d.put("intent", t.getIntent());
        d.put("status", t.getStatus());
        d.put("error", t.getError());
        ArrayNode metrics = Json.arr();
        for (JsonNode m : r.path("metrics")) {
            ObjectNode mo = Json.obj();
            for (String k : List.of("code", "name", "unit", "caliber", "caliber_sql", "source"))
                if (m.hasNonNull(k)) mo.put(k, truncate(m.get(k).asText(), 1500));
            metrics.add(mo);
        }
        d.set("metrics", metrics);
        d.set("time_range", r.path("time_range"));
        d.set("filters", r.path("filters"));
        ArrayNode steps = Json.arr();
        for (JsonNode st : r.path("sql_steps")) {
            steps.add(Json.obj().put("id", st.path("id").asText()).put("purpose", st.path("purpose").asText())
                    .put("sql", truncate(st.path("sql").asText(""), 4000)).put("rows", st.path("rows").asInt())
                    .put("explain", truncate(st.path("explain").asText(""), 600)));
        }
        d.set("sql_steps", steps);

        ObjectNode digest = Json.obj();
        digest.set("kpis", r.path("kpis"));
        ArrayNode charts = Json.arr();
        for (JsonNode c : r.path("charts")) {
            ObjectNode co = Json.obj();
            co.put("title", c.path("title").asText());
            co.put("type", c.path("type").asText());
            co.set("categories", head(c.path("categories"), 30));
            ArrayNode series = Json.arr();
            for (JsonNode sr : c.path("series")) {
                ObjectNode so = Json.obj();
                so.put("name", sr.path("name").asText());
                so.set("data", head(sr.path("data"), 30));
                series.add(so);
            }
            co.set("series", series);
            charts.add(co);
        }
        digest.set("charts", charts);
        JsonNode table = r.path("table");
        if (table.isObject()) {
            ObjectNode to = Json.obj();
            ArrayNode cols = Json.arr();
            for (JsonNode c : table.path("columns")) cols.add(c.path("name").asText());
            to.set("columns", cols);
            to.set("rows", head(table.path("rows"), 10));
            to.put("total", table.path("total").asLong());
            digest.set("table", to);
        }
        d.set("result_digest", digest);
        d.put("answer", truncate(t.getAnswer(), 3000));
        d.put("insights", truncate(r.path("insight").path("text").asText(""), 3000));
        d.put("rating", t.getRating());
        d.put("feedback", t.getFeedback());
        return d;
    }

    // ------------------------------------------------------------------ 辅助

    private static ArrayNode head(JsonNode arr, int n) {
        ArrayNode a = Json.arr();
        if (arr != null && arr.isArray()) {
            for (int i = 0; i < Math.min(n, arr.size()); i++) a.add(arr.get(i));
        }
        return a;
    }

    private SessionEvent newEvent(String sessionId, Long turnId, Long runId, String type, String name) {
        SessionEvent e = new SessionEvent();
        e.setSessionId(sessionId);
        e.setTurnId(turnId);
        e.setRunId(runId);
        e.setSeq(nextSeq(sessionId));
        e.setType(type);
        e.setName(name);
        e.setStatus("ok");
        e.setDurationMs(0L);
        e.setInputTokens(0);
        e.setOutputTokens(0);
        e.setCreatedAt(LocalDateTime.now());
        return e;
    }

    private void save(SessionEvent e) {
        eventMapper.insert(e);
        hub.publish(e.getSessionId(), "event", e);
    }

    private int nextSeq(String sessionId) {
        return seqs.computeIfAbsent(sessionId, k -> {
            SessionEvent last = eventMapper.selectOne(new LambdaQueryWrapper<SessionEvent>()
                    .eq(SessionEvent::getSessionId, k).orderByDesc(SessionEvent::getSeq).last("limit 1"));
            return new AtomicInteger(last == null ? 0 : last.getSeq());
        }).incrementAndGet();
    }

    /** 提问人标识：登录用户是 u:id；通道里提问（没有登录用户）由调用方在 options.asker 里给出「通道类型:发送人」 */
    static String askerOf(Long userId, JsonNode options) {
        if (userId != null) return "u:" + userId;
        String a = options == null ? "" : options.path("asker").asText("").trim();
        return a.isEmpty() ? null : truncate(a, 160);
    }

    public static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
