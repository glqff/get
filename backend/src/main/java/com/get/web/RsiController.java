package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.R;
import com.get.entity.Agent;
import com.get.entity.EvalEntities.EvalTask;
import com.get.entity.EvalEntities.RsiRun;
import com.get.entity.EvalEntities.RsiSchedule;
import com.get.mapper.Mappers.EvalTaskMapper;
import com.get.mapper.Mappers.RsiRunMapper;
import com.get.service.AgentLinkService;
import com.get.service.AgentService;
import com.get.service.RsiService;
import com.get.service.SpaceService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** RSI 自迭代：通过模型评测让大模型记忆库自我改进（分数提升才采纳候选记忆） */
@RestController
@RequestMapping("/api/rsi")
@RequiredArgsConstructor
public class RsiController {
    private final RsiService rsiService;
    private final RsiRunMapper runMapper;
    private final EvalTaskMapper taskMapper;
    private final SpaceService spaceService;
    private final AgentLinkService links;

    /** [{...run, evalTaskName, creator, agents}] */
    @GetMapping("/runs")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<List<ObjectNode>> runs() {
        String spaceId = UserContext.spaceId();
        List<RsiRun> runs = runMapper.selectList(new LambdaQueryWrapper<RsiRun>()
                .eq(RsiRun::getSpaceId, spaceId).orderByDesc(RsiRun::getId).last("limit 100"));
        Map<Long, String> taskNames = new HashMap<>();
        Map<Long, ObjectNode> users = new HashMap<>();
        Map<String, Agent> agents = links.agents(spaceId);
        Map<Long, Set<String>> byTask = links.byEvalTask(spaceId);
        List<ObjectNode> out = new ArrayList<>();
        for (RsiRun r : runs) {
            ObjectNode o = view(r, taskNames, users);
            o.set("agents", AgentLinkService.brief(rsiAgents(agents, byTask.get(r.getEvalTaskId())), agents));
            out.add(o);
        }
        return R.ok(out);
    }

    /** 自迭代用到的 Agent：问数主 Agent 重答评测题、记忆 Agent 提候选记忆，加上这个评测任务里参与过的 Agent（扩展 Agent 审核等） */
    private static Set<String> rsiAgents(Map<String, Agent> agents, Set<String> taskAgents) {
        Set<String> ids = new LinkedHashSet<>();
        String main = AgentLinkService.idOfKind(agents, AgentService.KIND_CHATBI);
        String memory = AgentLinkService.idOfKind(agents, AgentService.KIND_MEMORY);
        if (main != null) ids.add(main);
        if (memory != null) ids.add(memory);
        if (taskAgents != null) ids.addAll(taskAgents);
        return ids;
    }

    /** {name, evalTaskId, maxRounds(默认 3，上限 8), targetScore?} */
    @PostMapping("/runs")
    @RequirePerm(Perm.RSI_RUN)
    public R<RsiRun> start(@RequestBody JsonNode body) {
        BizException.check(body.hasNonNull("evalTaskId"), "请选择 benchmark 评测任务");
        Integer maxRounds = body.hasNonNull("maxRounds") ? Integer.valueOf(body.get("maxRounds").asInt(3)) : null;
        BigDecimal target = null;
        if (body.hasNonNull("targetScore") && !body.get("targetScore").asText("").isBlank()) {
            try {
                target = new BigDecimal(body.get("targetScore").asText().trim());
            } catch (NumberFormatException e) {
                throw new BizException("目标分必须是 0-100 的数字");
            }
        }
        return R.ok(rsiService.start(UserContext.spaceId(), body.path("name").asText(""), body.get("evalTaskId").asLong(),
                maxRounds, target, UserContext.userId()));
    }

    /** {run, iterations} */
    @GetMapping("/runs/{id}")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<Map<String, Object>> detail(@PathVariable Long id) {
        RsiRun run = rsiService.get(UserContext.spaceId(), id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run", view(run, new HashMap<>(), new HashMap<>()));
        out.put("iterations", rsiService.iterations(run.getId()));
        return R.ok(out);
    }

    @PostMapping("/runs/{id}/stop")
    @RequirePerm(Perm.RSI_RUN)
    public R<Void> stop(@PathVariable Long id) {
        rsiService.stop(rsiService.get(UserContext.spaceId(), id));
        return R.ok();
    }

    /** 每日定时：{enabled, runTime, evalTaskId, evalTaskName, maxRounds, targetScore, nextRunAt, lastRunAt, lastMessage, lastRun?, updatedByName} */
    @GetMapping("/schedule")
    @RequirePerm(Perm.EVAL_VIEW)
    public R<ObjectNode> schedule() {
        return R.ok(scheduleView(rsiService.schedule(UserContext.spaceId())));
    }

    /** {enabled, runTime(HH:mm), evalTaskId, maxRounds(1-8), targetScore?}；以设置人的身份定时发起 */
    @PutMapping("/schedule")
    @RequirePerm(Perm.RSI_RUN)
    public R<ObjectNode> saveSchedule(@RequestBody JsonNode body) {
        return R.ok(scheduleView(rsiService.saveSchedule(UserContext.spaceId(), body, UserContext.userId())));
    }

    private ObjectNode scheduleView(RsiSchedule s) {
        ObjectNode o = (ObjectNode) Json.tree(s);
        EvalTask t = s.getEvalTaskId() == null ? null : taskMapper.selectById(s.getEvalTaskId());
        o.put("evalTaskName", t == null ? null : t.getName());
        RsiRun last = s.getLastRunId() == null ? null : runMapper.selectById(s.getLastRunId());
        if (last != null) {
            ObjectNode l = Json.obj().put("id", last.getId()).put("name", last.getName()).put("status", last.getStatus())
                    .put("acceptedCount", last.getAcceptedCount() == null ? 0 : last.getAcceptedCount());
            l.put("baselineScore", last.getBaselineScore());
            l.put("bestScore", last.getBestScore());
            l.put("startedAt", last.getStartedAt() == null ? null : last.getStartedAt().toString());
            o.set("lastRun", l);
        }
        ObjectNode u = s.getUpdatedBy() == null ? null : spaceService.userBrief(s.getUpdatedBy());
        o.put("updatedByName", u == null ? null : u.path("displayName").asText(null));
        return o;
    }

    private ObjectNode view(RsiRun r, Map<Long, String> taskNames, Map<Long, ObjectNode> users) {
        ObjectNode o = (ObjectNode) Json.tree(r);
        String name = taskNames.computeIfAbsent(r.getEvalTaskId(), tid -> {
            EvalTask t = taskMapper.selectById(tid);
            return t == null ? "（评测任务已删除）" : t.getName();
        });
        o.put("evalTaskName", name);
        o.set("creator", users.computeIfAbsent(r.getCreatorId(), spaceService::userBrief));
        return o;
    }
}
