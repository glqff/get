package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.R;
import com.get.entity.Agent;
import com.get.entity.AgentRun;
import com.get.mapper.Mappers.AgentMapper;
import com.get.mapper.Mappers.AgentRunMapper;
import com.get.service.AgentService;
import com.get.service.ModelService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Agent 配置。每个空间固定两个内置 Agent（问数主 Agent / 记忆 Agent）：只能改模型与编排配置，不能删除。
 * 另外可以添加、修改、停用、删除扩展 Agent（审核 Agent，见 AgentService）。
 */
@RestController
@RequestMapping("/api/agents")
@RequiredArgsConstructor
public class AgentController {
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z][a-z0-9-]{2,39}");

    private final AgentService agentService;
    private final AgentMapper agentMapper;
    private final AgentRunMapper runMapper;
    private final ModelService modelService;

    @GetMapping
    public R<List<ObjectNode>> list() {
        String spaceId = UserContext.spaceId();
        String defaultRef = modelService.defaultRef(spaceId);
        List<Agent> agents = agentService.list(spaceId);
        Map<String, long[]> stats = reviewStats(spaceId, agents);
        List<ObjectNode> out = new ArrayList<>();
        for (Agent a : agents) {
            ObjectNode o = view(a, defaultRef);
            if (!AgentService.builtin(a)) {
                long[] s = stats.getOrDefault(a.getId(), new long[3]);
                // 近 7 天：审核了多少轮问数、其中打回过多少轮、最后仍没通过多少轮
                o.set("stats", Json.obj().put("days", 7).put("runs", s[0]).put("rejected", s[1]).put("failed", s[2]));
            }
            out.add(o);
        }
        return R.ok(out);
    }

    /** 扩展 Agent 近 7 天的审核情况（agent_run.detail 里记着每轮的结论），{agentId: [轮数, 打回过的轮数, 最后没通过的轮数]} */
    private Map<String, long[]> reviewStats(String spaceId, List<Agent> agents) {
        Map<String, long[]> out = new HashMap<>();
        List<String> ids = agents.stream().filter(a -> !AgentService.builtin(a)).map(Agent::getId).toList();
        if (ids.isEmpty()) return out;
        List<AgentRun> runs = runMapper.selectList(new LambdaQueryWrapper<AgentRun>()
                .select(AgentRun::getAgentId, AgentRun::getDetail)
                .eq(AgentRun::getSpaceId, spaceId).in(AgentRun::getAgentId, ids)
                .ge(AgentRun::getStartedAt, LocalDateTime.now().minusDays(7)).last("limit 20000"));
        for (AgentRun r : runs) {
            long[] s = out.computeIfAbsent(r.getAgentId(), k -> new long[3]);
            JsonNode d = r.getDetail() == null ? Json.obj() : r.getDetail();
            s[0]++;
            if (d.path("rejected").asInt(0) > 0) s[1]++;
            if (!"pass".equals(d.path("verdict").asText("pass"))) s[2]++;
        }
        return out;
    }

    /**
     * 添加扩展 Agent。body: {name, identifier, role, description?, modelRef?, config?:{enabled, prompt, maxRounds, onFail, effort}}
     * role 定了之后不能改（换环节请新建一个）。
     */
    @PostMapping
    @RequirePerm(Perm.AGENT_EDIT)
    public R<ObjectNode> create(@RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        String name = body.path("name").asText("").trim();
        BizException.check(!name.isEmpty() && name.length() <= 40, "名称不能为空，最长 40 个字");
        String identifier = body.path("identifier").asText("").trim().toLowerCase();
        BizException.check(IDENTIFIER.matcher(identifier).matches(), "标识要以小写字母开头，只能用小写字母、数字和连字符，3～40 位");
        String role = body.path("role").asText("").trim();
        BizException.check(AgentService.ROLES.contains(role), "挂载环节只能是 sql_review（SQL 审核）或 answer_review（回答审核）");
        String description = body.path("description").asText("").trim();
        BizException.check(description.length() <= 500, "说明最长 500 个字");

        List<Agent> all = agentService.list(spaceId);
        BizException.check(all.stream().filter(a -> !AgentService.builtin(a)).count() < AgentService.MAX_CUSTOM,
                "每个空间最多添加 " + AgentService.MAX_CUSTOM + " 个扩展 Agent");
        BizException.check(all.stream().noneMatch(a -> identifier.equals(a.getIdentifier())), "标识「" + identifier + "」已经被占用");
        BizException.check(all.stream().noneMatch(a -> name.equals(a.getName())), "已经有一个叫「" + name + "」的 Agent");

        String ref = body.path("modelRef").asText("").trim();
        if (!ref.isEmpty()) modelService.resolve(spaceId, ref);
        Agent a = agentService.createCustom(spaceId, name, identifier, description.isEmpty() ? null : description,
                ref.isEmpty() ? null : ref, AgentService.customConfig(body.get("config"), role));
        return R.ok(view(a, modelService.defaultRef(spaceId)));
    }

    /** 删除扩展 Agent。内置的问数主 Agent 和记忆 Agent 不能删除；它名下的用量记录保留 */
    @DeleteMapping("/{id}")
    @RequirePerm(Perm.AGENT_EDIT)
    public R<Void> delete(@PathVariable String id) {
        Agent a = agentMapper.selectById(id);
        if (a == null || !a.getSpaceId().equals(UserContext.spaceId())) throw BizException.notFound("Agent");
        BizException.check(!AgentService.builtin(a), "「" + a.getName() + "」是内置 Agent，不能删除");
        agentMapper.deleteById(a.getId());
        return R.ok();
    }

    /**
     * body: {modelRef?, config?}；modelRef 传空字符串表示清空（使用空间默认模型）。
     * 扩展 Agent 还可以改 name、description；它的 config 会按 AgentService.customConfig 规整，挂载环节（role）不能改。
     */
    @PutMapping("/{id}")
    @RequirePerm(Perm.AGENT_EDIT)
    public R<ObjectNode> update(@PathVariable String id, @RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        Agent a = agentMapper.selectById(id);
        if (a == null || !a.getSpaceId().equals(spaceId)) throw BizException.notFound("Agent");
        boolean custom = !AgentService.builtin(a);

        boolean changed = false;
        boolean clearDesc = false;
        if (custom && body.hasNonNull("name")) {
            String name = body.get("name").asText("").trim();
            BizException.check(!name.isEmpty() && name.length() <= 40, "名称不能为空，最长 40 个字");
            if (!name.equals(a.getName())) {
                BizException.check(agentService.list(spaceId).stream().noneMatch(x -> !x.getId().equals(a.getId()) && name.equals(x.getName())),
                        "已经有一个叫「" + name + "」的 Agent");
                a.setName(name);
                changed = true;
            }
        }
        if (custom && body.has("description")) {
            String description = body.path("description").asText("").trim();
            BizException.check(description.length() <= 500, "说明最长 500 个字");
            clearDesc = description.isEmpty() && a.getDescription() != null;
            if (!description.isEmpty()) a.setDescription(description);
            changed = true;
        }
        JsonNode cfg = body.get("config");
        if (cfg != null && !cfg.isNull()) {
            BizException.check(cfg.isObject(), "config 必须是 JSON 对象");
            BizException.check(Json.write(cfg).length() <= 60000, "config 内容过大");
            a.setConfig(custom ? AgentService.customConfig(cfg, a.getConfig() == null ? "" : a.getConfig().path("role").asText("")) : cfg);
            changed = true;
        }
        JsonNode ref = body.get("modelRef");
        boolean clearRef = false;
        if (ref != null) {
            String r = ref.isNull() ? "" : ref.asText().trim();
            if (r.isEmpty()) {
                clearRef = a.getModelRef() != null;
            } else {
                modelService.resolve(spaceId, r);
                a.setModelRef(r);
            }
            changed = true;
        }
        if (changed) {
            a.setVersion(a.getVersion() == null ? 1 : a.getVersion() + 1);
            agentMapper.updateById(a);
            // updateById 不会把字段写成 NULL，清空模型引用需单独更新
            if (clearRef) {
                agentMapper.update(null, new LambdaUpdateWrapper<Agent>().eq(Agent::getId, a.getId()).set(Agent::getModelRef, null));
            }
            if (clearDesc) {
                agentMapper.update(null, new LambdaUpdateWrapper<Agent>().eq(Agent::getId, a.getId()).set(Agent::getDescription, null));
            }
        }
        return R.ok(view(agentMapper.selectById(a.getId()), modelService.defaultRef(spaceId)));
    }

    private ObjectNode view(Agent a, String defaultRef) {
        ObjectNode o = (ObjectNode) Json.tree(a);
        boolean own = a.getModelRef() != null && !a.getModelRef().isBlank();
        // 实际生效的模型：Agent 自己指定的，否则空间默认模型（可能为空 = 尚未配置模型）
        o.put("effectiveModelRef", own ? a.getModelRef() : defaultRef);
        o.put("usingDefaultModel", !own);
        // 内置的两个不能删除；扩展 Agent 的挂载环节放到顶层，前端不用再去 config 里找
        o.put("builtin", AgentService.builtin(a));
        if (!AgentService.builtin(a)) o.put("role", a.getConfig() == null ? "" : a.getConfig().path("role").asText(""));
        return o;
    }
}
