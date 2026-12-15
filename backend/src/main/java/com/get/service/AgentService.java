package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.Agent;
import com.get.mapper.Mappers.AgentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * 每个空间固定两个内置 Agent（不能删除）：
 * - chatbi：问数主 Agent，负责「向量化 → 意图识别 → 指标元数据 → Harness → SQL → 查询 → 输出」，对记忆库只读；
 * - memory：记忆 Agent，唯一能写大模型记忆库（拷贝用户库、回合反思、RSI 自迭代），与主链路完全分开。
 * 另外可以添加扩展 Agent（kind=custom）。目前是「审核 Agent」，按 config.role 挂在问数链路的一个环节上：
 * - sql_review：主 Agent 生成 SQL 之后、执行之前审核，不准确就打回重写；
 * - answer_review：主 Agent 写完回答之后审核文字和数据是否一致，不一致就打回重写。
 * 它们用自己的模型和审核要点，用量单独记在自己名下（agent_run.agent_id）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentService {
    public static final String KIND_CHATBI = "chatbi";
    public static final String KIND_MEMORY = "memory";
    public static final String KIND_CUSTOM = "custom";
    public static final String ROLE_SQL_REVIEW = "sql_review";
    public static final String ROLE_ANSWER_REVIEW = "answer_review";
    /** 扩展 Agent 能挂的环节 */
    public static final Set<String> ROLES = Set.of(ROLE_SQL_REVIEW, ROLE_ANSWER_REVIEW);
    /** 每个空间最多添加几个扩展 Agent（每多一个启用的，每轮问数就多一次模型调用） */
    public static final int MAX_CUSTOM = 10;
    private static final Set<String> EFFORTS = Set.of("low", "medium", "high");

    private final AgentMapper agentMapper;

    public Agent main(String spaceId) {
        return byKind(spaceId, KIND_CHATBI);
    }

    public Agent memory(String spaceId) {
        return byKind(spaceId, KIND_MEMORY);
    }

    /** 内置的两个在前（主 Agent、记忆 Agent），自己添加的按添加顺序排 */
    public List<Agent> list(String spaceId) {
        ensure(spaceId);
        List<Agent> all = new ArrayList<>(agentMapper.selectList(new LambdaQueryWrapper<Agent>()
                .eq(Agent::getSpaceId, spaceId).orderByAsc(Agent::getCreatedAt).orderByAsc(Agent::getId)));
        all.sort(Comparator.comparingInt(a -> KIND_CHATBI.equals(a.getKind()) ? 0 : KIND_MEMORY.equals(a.getKind()) ? 1 : 2));
        return all;
    }

    public static boolean builtin(Agent a) {
        return !KIND_CUSTOM.equals(a.getKind());
    }

    /** 本空间的一个扩展 Agent；不存在、不属于本空间或是内置 Agent 时返回 null */
    public Agent customById(String spaceId, String id) {
        Agent a = id == null ? null : agentMapper.selectById(id);
        return a == null || !spaceId.equals(a.getSpaceId()) || builtin(a) ? null : a;
    }

    /** 自己添加的扩展 Agent，按添加顺序 */
    public List<Agent> custom(String spaceId) {
        return agentMapper.selectList(new LambdaQueryWrapper<Agent>().eq(Agent::getSpaceId, spaceId).eq(Agent::getKind, KIND_CUSTOM)
                .orderByAsc(Agent::getCreatedAt).orderByAsc(Agent::getId));
    }

    /** 已启用的扩展 Agent：问数时随 payload 下发给执行器；同一个环节有多个时按添加顺序依次把关 */
    public List<Agent> customEnabled(String spaceId) {
        List<Agent> out = new ArrayList<>();
        for (Agent a : custom(spaceId)) {
            JsonNode c = a.getConfig();
            if (c != null && c.path("enabled").asBoolean(true) && ROLES.contains(c.path("role").asText(""))) out.add(a);
        }
        return out;
    }

    /**
     * 规整扩展 Agent 的配置，只保留认识的键：
     * {role, enabled, prompt 审核要点, maxRounds 最多打回几次(0~3), onFail 打回次数用完仍不通过时 continue|stop, effort low|medium|high}
     */
    public static ObjectNode customConfig(JsonNode in, String role) {
        JsonNode c = in == null || !in.isObject() ? Json.obj() : in;
        String prompt = c.path("prompt").asText("").trim();
        BizException.check(prompt.length() <= 4000, "审核要点最长 4000 个字");
        ObjectNode out = Json.obj();
        out.put("role", role);
        out.put("enabled", c.path("enabled").asBoolean(true));
        out.put("prompt", prompt);
        out.put("maxRounds", Math.max(0, Math.min(3, c.path("maxRounds").asInt(1))));
        out.put("onFail", "stop".equals(c.path("onFail").asText("")) ? "stop" : "continue");
        String effort = c.path("effort").asText("medium");
        out.put("effort", EFFORTS.contains(effort) ? effort : "medium");
        return out;
    }

    public Agent createCustom(String spaceId, String name, String identifier, String description, String modelRef, ObjectNode config) {
        Agent a = new Agent();
        a.setId(Json.uuid());
        a.setSpaceId(spaceId);
        a.setName(name);
        a.setIdentifier(identifier);
        a.setKind(KIND_CUSTOM);
        a.setDescription(description);
        a.setStatus("available");
        a.setVersion(1);
        a.setModelRef(modelRef);
        a.setConfig(config);
        agentMapper.insert(a);
        return agentMapper.selectById(a.getId());
    }

    private Agent byKind(String spaceId, String kind) {
        Agent a = find(spaceId, kind);
        if (a == null) {
            ensure(spaceId);
            a = find(spaceId, kind);
        }
        return a;
    }

    private Agent find(String spaceId, String kind) {
        return agentMapper.selectOne(new LambdaQueryWrapper<Agent>()
                .eq(Agent::getSpaceId, spaceId).eq(Agent::getKind, kind).last("limit 1"));
    }

    public synchronized void ensure(String spaceId) {
        if (find(spaceId, KIND_CHATBI) == null) {
            ObjectNode cfg = Json.obj();
            cfg.put("historyTurns", 6);
            cfg.put("autoRegisterMetric", true);
            cfg.put("autoReflect", true);
            cfg.set("effort", Json.obj().put("intent", "low").put("plan", "medium").put("insight", "low"));
            cfg.put("extraPrompt", "");
            insert(spaceId, "问数主 Agent", "chatbi", KIND_CHATBI,
                    "把自然语言问题转成指标 / 明细 / 分析结果：向量化 → 意图识别 → 读取指标元数据 → 数据过滤 Harness → 生成 SQL → 分段查询 → 整理图表与话术。对记忆库只读。", cfg);
        }
        if (find(spaceId, KIND_MEMORY) == null) {
            ObjectNode cfg = Json.obj();
            cfg.put("autoReflect", true);
            cfg.put("maxOpsPerTurn", 3);
            cfg.put("minConfidence", 0.6);
            cfg.put("extraPrompt", "");
            insert(spaceId, "记忆 Agent", "memory-curator", KIND_MEMORY,
                    "唯一可以写入大模型记忆库的 Agent：拷贝用户记忆库、对每轮问数做反思沉淀、在 RSI 中依据评测失败用例提出并验证记忆改动。与问数主链路完全分开。", cfg);
        }
    }

    private void insert(String spaceId, String name, String identifier, String kind, String desc, ObjectNode cfg) {
        Agent a = new Agent();
        a.setId(Json.uuid());
        a.setSpaceId(spaceId);
        a.setName(name);
        a.setIdentifier(identifier);
        a.setKind(kind);
        a.setDescription(desc);
        a.setStatus("available");
        a.setVersion(1);
        a.setConfig(cfg);
        agentMapper.insert(a);
    }

    @EventListener
    public void onSpaceCreated(SpaceCreatedEvent e) {
        try {
            ensure(e.spaceId());
        } catch (Exception ex) {
            log.warn("seed agents failed: {}", ex.getMessage());
        }
    }
}
