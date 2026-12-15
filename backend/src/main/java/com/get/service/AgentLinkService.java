package com.get.service;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.Json;
import com.get.entity.Agent;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 记录和 Agent 的关联：一个问数回合、一个评测任务有哪些 Agent 参与过（都来自 agent_run：问数、审核、反思、评测打分），
 * 以及按名称 / 标识模糊匹配 Agent。人工打标、问数评测、RSI 的「搜索 Agent」和抽样都用它。
 */
@Service
@RequiredArgsConstructor
public class AgentLinkService {
    public static final Map<String, String> KIND_LABEL = Map.of(
            AgentService.KIND_CHATBI, "问数主 Agent", AgentService.KIND_MEMORY, "记忆 Agent", AgentService.KIND_CUSTOM, "扩展 Agent");

    private final AgentService agentService;
    private final JdbcTemplate jdbc;

    /** 空间里的 Agent，按 问数主 Agent → 记忆 Agent → 扩展 Agent 排列 */
    public Map<String, Agent> agents(String spaceId) {
        Map<String, Agent> out = new LinkedHashMap<>();
        for (Agent a : agentService.list(spaceId)) out.put(a.getId(), a);
        return out;
    }

    /** 关键词按空格分成几个词（最多 8 个），转小写 */
    public static List<String> words(String q) {
        List<String> out = new ArrayList<>();
        if (q == null) return out;
        for (String w : q.trim().toLowerCase(Locale.ROOT).split("\\s+")) {
            if (!w.isEmpty() && out.size() < 8) out.add(w);
        }
        return out;
    }

    /** 文本里是否包含所有关键词（不分大小写）；没有关键词算命中 */
    public static boolean matches(String text, List<String> words) {
        String t = text == null ? "" : text.toLowerCase(Locale.ROOT);
        for (String w : words) if (!t.contains(w)) return false;
        return true;
    }

    /** 名称、标识或类型（问数主 Agent / 记忆 Agent / 扩展 Agent）里包含所有关键词的 Agent；q 为空时返回 null，表示不按 Agent 过滤 */
    public List<String> match(String spaceId, String q) {
        List<String> words = words(q);
        if (words.isEmpty()) return null;
        List<String> ids = new ArrayList<>();
        for (Agent a : agents(spaceId).values()) {
            if (matches(a.getName() + " " + a.getIdentifier() + " " + KIND_LABEL.getOrDefault(a.getKind(), ""), words)) ids.add(a.getId());
        }
        return ids;
    }

    /** 每个回合有哪些 Agent 跑过：{turnId: [agentId...]} */
    public Map<Long, Set<String>> byTurn(String spaceId, Collection<Long> turnIds) {
        Map<Long, Set<String>> out = new HashMap<>();
        List<Long> ids = turnIds == null ? List.of() : turnIds.stream().filter(x -> x != null).distinct().toList();
        if (ids.isEmpty()) return out;
        List<Object> args = new ArrayList<>();
        args.add(spaceId);
        args.addAll(ids);
        jdbc.query("SELECT DISTINCT turn_id, agent_id FROM agent_run WHERE space_id = ? AND turn_id IN (" + marks(ids.size()) + ")",
                (RowCallbackHandler) rs -> {
                    out.computeIfAbsent(rs.getLong("turn_id"), k -> new LinkedHashSet<>()).add(rs.getString("agent_id"));
                }, args.toArray());
        return out;
    }

    /** 每个评测任务跑评测时有哪些 Agent 参与过（问数主 Agent 答题、扩展 Agent 审核、评测打分）：{taskId: [agentId...]} */
    public Map<Long, Set<String>> byEvalTask(String spaceId) {
        Map<Long, Set<String>> out = new HashMap<>();
        jdbc.query("""
                SELECT DISTINCT e.task_id, r.agent_id FROM eval_result e
                JOIN agent_run r ON r.turn_id = e.turn_id AND r.space_id = e.space_id
                WHERE e.space_id = ? AND e.task_id IS NOT NULL AND e.turn_id IS NOT NULL
                """, (RowCallbackHandler) rs -> {
            out.computeIfAbsent(rs.getLong("task_id"), k -> new LinkedHashSet<>()).add(rs.getString("agent_id"));
        }, spaceId);
        return out;
    }

    /** 问数主 Agent / 记忆 Agent 的 id（没有时为 null） */
    public static String idOfKind(Map<String, Agent> agents, String kind) {
        for (Agent a : agents.values()) if (kind.equals(a.getKind())) return a.getId();
        return null;
    }

    /** [{id, name, kind, identifier}]，按空间里 Agent 的顺序排列；已删除的 Agent 跳过 */
    public static ArrayNode brief(Collection<String> ids, Map<String, Agent> agents) {
        ArrayNode out = Json.arr();
        if (ids == null || ids.isEmpty()) return out;
        Set<String> want = new LinkedHashSet<>(ids);
        for (Agent a : agents.values()) {
            if (!want.contains(a.getId())) continue;
            ObjectNode o = Json.obj();
            o.put("id", a.getId());
            o.put("name", a.getName());
            o.put("kind", a.getKind());
            o.put("identifier", a.getIdentifier());
            out.add(o);
        }
        return out;
    }

    /** 记录关联的 Agent 里有没有命中搜索的 */
    public static boolean hits(Collection<String> ids, List<String> matched) {
        if (matched == null) return true;
        if (ids == null) return false;
        for (String id : ids) if (matched.contains(id)) return true;
        return false;
    }

    public static String marks(int n) {
        return String.join(",", java.util.Collections.nCopies(n, "?"));
    }
}
