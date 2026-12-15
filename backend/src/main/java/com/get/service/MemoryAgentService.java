package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.Json;
import com.get.entity.Agent;
import com.get.entity.ChatTurn;
import com.get.entity.OpsEntities.MemoryDoc;
import com.get.entity.OpsEntities.MemoryStore;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.MemoryDocMapper;
import com.get.mapper.Mappers.MemoryStoreMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 记忆 Agent 的编排（第二类 Agent）。只有这里会写大模型记忆库，且与问数主链路完全分开：
 * 独立线程池、独立执行器接口（/memory/*）、独立 agent_run（trigger=memory）。
 * <ul>
 *   <li>reflect：每轮问数结束后异步反思，沉淀术语映射 / SQL 范式 / 纠错经验 / 用户偏好；</li>
 *   <li>sync：把用户记忆库拷贝到大模型记忆库，双方都改过的条目用模型合并（以人工内容为准）；</li>
 *   <li>propose / accept / reject：RSI 中依据评测失败用例提出候选记忆，分数提升才采纳。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryAgentService {
    private final ChatTurnMapper turnMapper;
    private final MemoryDocMapper docMapper;
    private final MemoryStoreMapper storeMapper;
    private final MemoryService memoryService;
    private final AgentService agentService;
    private final ModelService modelService;
    private final UsageRecorder usageRecorder;
    private final ExecutorClient executor;
    private final ObjectProvider<RunService> runService;

    /** 单线程串行处理，避免并发写同一条记忆 */
    private final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "memory-agent");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    // ------------------------------------------------------------------ 回合反思

    public void reflectAsync(Long turnId) {
        pool.submit(() -> {
            try {
                ChatTurn t = turnMapper.selectById(turnId);
                if (t != null) reflect(t.getSpaceId(), List.of(t), t.getUserId());
            } catch (Exception e) {
                log.warn("memory reflect turn {} failed: {}", turnId, e.getMessage());
                mark(List.of(turnId), "failed");
            }
        });
    }

    /** 手动触发：对某个会话（或全空间）尚未处理的最近回合做一次反思 */
    public ObjectNode reflectNow(String spaceId, String sessionIdOrNull, Long userId) {
        LambdaQueryWrapper<ChatTurn> w = new LambdaQueryWrapper<ChatTurn>()
                .eq(ChatTurn::getSpaceId, spaceId).eq(ChatTurn::getStatus, "success")
                .in(ChatTurn::getIntent, "metric", "detail", "analysis");
        if (sessionIdOrNull != null && !sessionIdOrNull.isBlank()) w.eq(ChatTurn::getSessionId, sessionIdOrNull);
        else w.in(ChatTurn::getMemoryStatus, "pending", "skipped", "failed");
        List<ChatTurn> turns = turnMapper.selectList(w.orderByDesc(ChatTurn::getId).last("limit 8"));
        int ops = turns.isEmpty() ? 0 : reflect(spaceId, turns, userId);
        return Json.obj().put("turns", turns.size()).put("ops", ops);
    }

    private int reflect(String spaceId, List<ChatTurn> turns, Long userId) {
        Agent agent = agentService.memory(spaceId);
        List<Long> ids = turns.stream().map(ChatTurn::getId).toList();
        JsonNode cfg = agent.getConfig() == null ? Json.obj() : agent.getConfig();
        long t0 = System.currentTimeMillis();
        String ref = null;
        try {
            ArrayNode models = modelService.specs(spaceId, agent.getModelRef());
            ref = models.path(0).path("ref").asText(null);
            ArrayNode digests = Json.arr();
            for (ChatTurn t : turns) digests.add(runService.getObject().turnDigest(t));
            ObjectNode body = baseBody(spaceId, models);
            body.set("turns", digests);
            body.set("agent_config", cfg);
            JsonNode resp = executor.post("/memory/reflect", body, 300);
            List<MemoryDoc> changed = apply(spaceId, resp.path("ops"), "agent", "active",
                    "turn:" + ids.get(0), cfg.path("maxOpsPerTurn").asInt(3), cfg.path("minConfidence").asDouble(0.6));
            mark(ids, "done");
            ObjectNode detail = Json.obj();
            detail.set("turnIds", Json.tree(ids));
            detail.set("ops", resp.path("ops"));
            detail.put("applied", changed.size());
            usageRecorder.record(spaceId, agent.getId(), turns.get(0).getSessionId(), ids.get(0), userId, "memory", "reflect",
                    ref, resp.path("usage"), System.currentTimeMillis() - t0, "success", null, detail);
            return changed.size();
        } catch (Exception e) {
            mark(ids, "failed");
            usageRecorder.record(spaceId, agent.getId(), turns.get(0).getSessionId(), ids.get(0), userId, "memory", "reflect",
                    ref, null, System.currentTimeMillis() - t0, "failed", e.getMessage(), null);
            throw e;
        }
    }

    private void mark(List<Long> turnIds, String status) {
        try {
            turnMapper.update(null, new LambdaUpdateWrapper<ChatTurn>().in(ChatTurn::getId, turnIds).set(ChatTurn::getMemoryStatus, status));
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ 用户库 → 大模型库

    /** 拷贝用户记忆库；双方都改过的条目交给模型合并（冲突以人工内容为准） */
    public ObjectNode syncNow(String spaceId, Long userId) {
        MemoryService.SyncResult r = memoryService.syncUserToLlm(spaceId);
        int merged = 0;
        if (!r.diverged().isEmpty()) {
            Agent agent = agentService.memory(spaceId);
            ArrayNode models = modelService.specs(spaceId, agent.getModelRef());
            String ref = models.path(0).path("ref").asText(null);
            for (long[] pair : r.diverged()) {
                long t0 = System.currentTimeMillis();
                try {
                    MemoryDoc u = docMapper.selectById(pair[0]);
                    MemoryDoc l = docMapper.selectById(pair[1]);
                    if (u == null || l == null) continue;
                    ObjectNode body = Json.obj();
                    body.set("models", models);
                    body.set("human", Json.obj().put("title", u.getTitle()).put("content", u.getContent()));
                    body.set("llm", Json.obj().put("title", l.getTitle()).put("content", l.getContent()));
                    JsonNode resp = executor.post("/memory/merge", body, 300);
                    String content = resp.path("content").asText("");
                    if (content.isBlank()) continue;
                    memoryService.updateDoc(l, new MemoryService.DocInput(resp.path("title").asText(u.getTitle()), null, content,
                                    u.getCategory(), null, "agent", null, null, "active", null, u.getVersion()),
                            "merge", resp.path("reason").asText("合并用户记忆库的更新"), MemoryService.AGENT_OPERATOR, "user-doc:" + u.getId());
                    merged++;
                    usageRecorder.record(spaceId, agent.getId(), null, null, userId, "memory", "sync", ref, resp.path("usage"),
                            System.currentTimeMillis() - t0, "success", null, Json.obj().put("userDocId", u.getId()).put("llmDocId", l.getId()));
                } catch (Exception e) {
                    log.warn("merge memory {} failed: {}", pair[1], e.getMessage());
                }
            }
        }
        return Json.obj().put("copied", r.copied()).put("refreshed", r.refreshed()).put("archived", r.archived()).put("merged", merged);
    }

    // ------------------------------------------------------------------ RSI：候选记忆

    /** 依据评测失败用例提出候选记忆（status=candidate，仅在带 candidate 的评测重放中生效） */
    public List<MemoryDoc> propose(String spaceId, JsonNode failures, String sourceRef, Long userId) {
        Agent agent = agentService.memory(spaceId);
        long t0 = System.currentTimeMillis();
        ArrayNode models = modelService.specs(spaceId, agent.getModelRef());
        String ref = models.path(0).path("ref").asText(null);
        ObjectNode body = baseBody(spaceId, models);
        body.set("failures", failures);
        body.set("agent_config", agent.getConfig() == null ? Json.obj() : agent.getConfig());
        JsonNode resp = executor.post("/memory/propose", body, 420);
        List<MemoryDoc> docs = apply(spaceId, resp.path("ops"), "rsi", "candidate", sourceRef, 6, 0);
        ObjectNode detail = Json.obj();
        detail.put("sourceRef", sourceRef);
        detail.set("ops", resp.path("ops"));
        detail.put("candidates", docs.size());
        usageRecorder.record(spaceId, agent.getId(), null, null, userId, "rsi", "propose", ref, resp.path("usage"),
                System.currentTimeMillis() - t0, "success", null, detail);
        return docs;
    }

    public void accept(List<Long> docIds, String sourceRef) {
        for (Long id : docIds) {
            MemoryDoc d = docMapper.selectById(id);
            if (d != null && "candidate".equals(d.getStatus())) {
                memoryService.setStatus(d, "active", "accept", "RSI 验证分数提升，采纳", MemoryService.AGENT_OPERATOR, sourceRef);
            }
        }
    }

    public void reject(List<Long> docIds, String sourceRef) {
        for (Long id : docIds) {
            MemoryDoc d = docMapper.selectById(id);
            if (d != null && "candidate".equals(d.getStatus())) {
                memoryService.setStatus(d, "rejected", "reject", "RSI 验证分数未提升，否决", MemoryService.AGENT_OPERATOR, sourceRef);
            }
        }
    }

    // ------------------------------------------------------------------ 应用记忆 Agent 的输出

    /**
     * ops: [{op: add|update|merge|noop, target_id, title, category, content, tags, confidence, reason}]
     * update/merge 只允许作用于本空间大模型记忆库中的条目；candidate 模式下一律作为新增候选，便于整体采纳/否决。
     */
    private List<MemoryDoc> apply(String spaceId, JsonNode ops, String source, String status, String sourceRef, int maxOps, double minConfidence) {
        List<MemoryDoc> changed = new ArrayList<>();
        if (ops == null || !ops.isArray()) return changed;
        MemoryStore llm = memoryService.defaultStore(spaceId, MemoryService.KIND_LLM);
        List<String> llmStores = memoryService.storeIds(spaceId, MemoryService.KIND_LLM);
        for (JsonNode op : ops) {
            if (changed.size() >= maxOps) break;
            String kind = op.path("op").asText("noop");
            String title = op.path("title").asText("").trim();
            String content = op.path("content").asText("").trim();
            if ("noop".equals(kind) || title.isEmpty() || content.isEmpty()) continue;
            double conf = op.path("confidence").asDouble(0.7);
            if (conf < minConfidence) continue;
            BigDecimal confidence = BigDecimal.valueOf(Math.max(0, Math.min(1, conf))).setScale(3, java.math.RoundingMode.HALF_UP);
            String category = op.path("category").asText("note");
            List<String> tags = Json.strings(op.path("tags"));
            String reason = op.path("reason").asText(null);
            try {
                MemoryDoc target = null;
                if (!"candidate".equals(status) && ("update".equals(kind) || "merge".equals(kind)) && op.path("target_id").asLong(0) > 0) {
                    MemoryDoc d = docMapper.selectById(op.path("target_id").asLong());
                    if (d != null && spaceId.equals(d.getSpaceId()) && llmStores.contains(d.getStoreId())) target = d;
                }
                if (target == null && !"candidate".equals(status)) {
                    // 同名条目已经存在：当作对它的更新，而不是再新增一条；内容没变就什么都不做
                    MemoryDoc same = docMapper.selectOne(new LambdaQueryWrapper<MemoryDoc>().in(MemoryDoc::getStoreId, llmStores)
                            .eq(MemoryDoc::getTitle, title).eq(MemoryDoc::getStatus, "active").orderByDesc(MemoryDoc::getId).last("limit 1"));
                    if (same != null) {
                        String a = content.replaceAll("\\s+", ""), b = same.getContent() == null ? "" : same.getContent().replaceAll("\\s+", "");
                        if (a.equals(b)) continue;
                        target = same;
                        kind = "update";
                    }
                }
                if (target != null) {
                    changed.add(memoryService.updateDoc(target, new MemoryService.DocInput(title, null, content, category, tags, source,
                            null, confidence, "active", null, null), "merge".equals(kind) ? "merge" : "update", reason,
                            MemoryService.AGENT_OPERATOR, sourceRef));
                } else {
                    MemoryDoc created = memoryService.createDoc(llm, new MemoryService.DocInput(title, null, content, category, tags, source,
                            null, confidence, status, null, null), MemoryService.AGENT_OPERATOR, sourceRef);
                    changed.add(created);
                }
            } catch (Exception e) {
                log.warn("apply memory op '{}' failed: {}", title, e.getMessage());
            }
        }
        return changed;
    }

    private ObjectNode baseBody(String spaceId, ArrayNode models) {
        ObjectNode body = Json.obj();
        body.set("models", models);
        body.put("space_id", spaceId);
        body.set("user_store_ids", Json.arr(memoryService.storeIds(spaceId, MemoryService.KIND_USER)));
        body.set("llm_store_ids", Json.arr(memoryService.storeIds(spaceId, MemoryService.KIND_LLM)));
        return body;
    }
}
