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
import com.get.config.AppProperties;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.MetricOpsEntities.MetricAutoConfig;
import com.get.entity.MetricOpsEntities.MetricParseRun;
import com.get.entity.MetricOpsEntities.MetricTask;
import com.get.entity.MetricOpsEntities.MetricTaskRun;
import com.get.entity.OpsEntities.MessageChannel;
import com.get.entity.User;
import com.get.mapper.CoreMappers.UserMapper;
import com.get.mapper.Mappers.MessageChannelMapper;
import com.get.mapper.Mappers.MetricDefMapper;
import com.get.service.MetricAutoParseService;
import com.get.service.MetricTaskService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 指标治理：按提问频次自动解析（/api/metric-auto/**）、治理推送与阈值定时任务（/api/metric-tasks/**）。
 * 推送用的图表图片 /api/public/charts/{name}.png 不需要登录（钉钉要能拉到图）。
 */
@RestController
@RequiredArgsConstructor
public class MetricOpsController {
    private final MetricAutoParseService autoParse;
    private final MetricTaskService taskService;
    private final MetricDefMapper metricMapper;
    private final MessageChannelMapper channelMapper;
    private final UserMapper userMapper;
    private final AppProperties props;

    // ================================================================== 自动解析

    @GetMapping("/api/metric-auto/config")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<ObjectNode> config() {
        return R.ok(configView(autoParse.config(UserContext.spaceId())));
    }

    @PutMapping("/api/metric-auto/config")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<ObjectNode> saveConfig(@RequestBody JsonNode b) {
        return R.ok(configView(autoParse.saveConfig(UserContext.spaceId(), b, UserContext.userId())));
    }

    /** 手动解析某一天（T，默认昨天）的问数记录 */
    @PostMapping("/api/metric-auto/run")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<ObjectNode> run(@RequestBody(required = false) JsonNode b) {
        LocalDate day = LocalDate.now().minusDays(1);
        String s = b == null ? "" : b.path("bizDate").asText("");
        if (!s.isBlank()) {
            try {
                day = LocalDate.parse(s.trim());
            } catch (DateTimeParseException e) {
                throw new BizException("日期格式应为 yyyy-MM-dd");
            }
        }
        Long id = autoParse.start(UserContext.spaceId(), day, "manual", UserContext.userId());
        return R.ok(Json.obj().put("runId", id).put("bizDate", day.toString()));
    }

    @GetMapping("/api/metric-auto/runs")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<List<MetricParseRun>> runs(@RequestParam(defaultValue = "30") int limit) {
        return R.ok(autoParse.runs(UserContext.spaceId(), limit));
    }

    /** 一个批次的候选与结论；新登记 / 匹配到的指标附上当前的名字和编码 */
    @GetMapping("/api/metric-auto/runs/{id}")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<ObjectNode> runDetail(@PathVariable Long id) {
        String spaceId = UserContext.spaceId();
        MetricParseRun run = autoParse.run(spaceId, id);
        List<ObjectNode> list = new ArrayList<>();
        var cands = autoParse.candidates(run.getId());
        List<Long> ids = cands.stream().map(c -> c.getMetricId()).filter(x -> x != null).distinct().toList();
        Map<Long, MetricDef> metrics = ids.isEmpty() ? Map.of() : metricMapper.selectList(new LambdaQueryWrapper<MetricDef>()
                        .select(MetricDef::getId, MetricDef::getCode, MetricDef::getName, MetricDef::getStatus).in(MetricDef::getId, ids))
                .stream().collect(Collectors.toMap(MetricDef::getId, Function.identity()));
        for (var c : cands) {
            ObjectNode o = (ObjectNode) Json.tree(c);
            MetricDef m = c.getMetricId() == null ? null : metrics.get(c.getMetricId());
            if (m != null) o.set("metric", Json.obj().put("id", m.getId()).put("code", m.getCode()).put("name", m.getName()).put("status", m.getStatus()));
            list.add(o);
        }
        ObjectNode out = Json.obj();
        out.set("run", Json.tree(run));
        out.set("candidates", Json.tree(list));
        return R.ok(out);
    }

    private ObjectNode configView(MetricAutoConfig c) {
        ObjectNode o = (ObjectNode) Json.tree(c);
        o.put("running", autoParse.isRunning(c.getSpaceId()));
        // 下一次定时解析：今天还没解析昨天（T）→ 今天到点（已过点则一分钟内）；已经解析过 → 明天到点
        LocalDateTime now = LocalDateTime.now();
        LocalTime at = LocalTime.parse(c.getRunTime());
        LocalDate t = now.toLocalDate().minusDays(1);
        boolean doneToday = c.getLastBizDate() != null && !c.getLastBizDate().isBefore(t);
        LocalDateTime next = (doneToday ? now.toLocalDate().plusDays(1) : now.toLocalDate()).atTime(at);
        if (next.isBefore(now)) next = now.plusMinutes(1).withSecond(0).withNano(0);
        if (Boolean.TRUE.equals(c.getEnabled())) o.put("nextRunAt", next.toString());
        return o;
    }

    // ================================================================== 治理推送 / 阈值定时任务

    @GetMapping("/api/metric-tasks")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<List<ObjectNode>> tasks(@RequestParam(required = false) String kind) {
        String spaceId = UserContext.spaceId();
        List<MetricTask> list = taskService.list(spaceId, kind);
        Map<String, MessageChannel> chans = channelMapper.selectList(new LambdaQueryWrapper<MessageChannel>().eq(MessageChannel::getSpaceId, spaceId))
                .stream().collect(Collectors.toMap(MessageChannel::getId, Function.identity()));
        List<Long> metricIds = list.stream().map(MetricTask::getMetricId).filter(x -> x != null).distinct().toList();
        Map<Long, MetricDef> metrics = metricIds.isEmpty() ? Map.of() : metricMapper.selectList(new LambdaQueryWrapper<MetricDef>()
                        .select(MetricDef::getId, MetricDef::getCode, MetricDef::getName, MetricDef::getUnit, MetricDef::getDimensions)
                        .in(MetricDef::getId, metricIds)).stream().collect(Collectors.toMap(MetricDef::getId, Function.identity()));
        List<Long> ownerIds = list.stream().map(MetricTask::getOwnerId).filter(x -> x != null).distinct().toList();
        Map<Long, User> owners = ownerIds.isEmpty() ? Map.of() : userMapper.selectBatchIds(ownerIds).stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
        List<ObjectNode> out = new ArrayList<>();
        for (MetricTask t : list) {
            ObjectNode o = (ObjectNode) Json.tree(t);
            MessageChannel ch = chans.get(t.getChannelId());
            if (ch != null) o.set("channel", Json.obj().put("id", ch.getId()).put("name", ch.getName()).put("type", ch.getType()).put("status", ch.getStatus()));
            MetricDef m = t.getMetricId() == null ? null : metrics.get(t.getMetricId());
            if (m != null) o.set("metric", Json.obj().put("id", m.getId()).put("code", m.getCode()).put("name", m.getName())
                    .put("unit", m.getUnit() == null ? "" : m.getUnit()).set("dimensions", m.getDimensions() == null ? Json.arr() : m.getDimensions()));
            User u = t.getOwnerId() == null ? null : owners.get(t.getOwnerId());
            o.put("ownerName", u == null ? "" : u.getDisplayName());
            o.put("canEdit", canEdit(t));
            out.add(o);
        }
        return R.ok(out);
    }

    @PostMapping("/api/metric-tasks")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<MetricTask> create(@RequestBody JsonNode b) {
        return R.ok(taskService.create(UserContext.spaceId(), b, UserContext.userId()));
    }

    @PutMapping("/api/metric-tasks/{id}")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<MetricTask> update(@PathVariable Long id, @RequestBody JsonNode b) {
        return R.ok(taskService.update(editable(id), b));
    }

    @DeleteMapping("/api/metric-tasks/{id}")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<Void> delete(@PathVariable Long id) {
        taskService.delete(editable(id));
        return R.ok();
    }

    /**
     * 预览：取数、判断阈值、组卡片，并渲染出所选通道实际会发出的消息体。不发送。
     * 请求体带 id 时预览已保存的任务（可叠加未保存的修改）；不带 id 时按请求体里的配置预览（新建时用）。
     */
    @PostMapping("/api/metric-tasks/preview")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<ObjectNode> preview(@RequestBody JsonNode b) {
        String spaceId = UserContext.spaceId();
        MetricTask t;
        if (b.hasNonNull("id")) {
            MetricTask cur = taskService.get(spaceId, b.get("id").asLong());
            t = taskService.fromBody(spaceId, cur, b);
        } else {
            t = taskService.fromBody(spaceId, null, b);
            t.setName(t.getName() == null ? "预览" : t.getName());
            t.setOwnerId(UserContext.userId());
        }
        return R.ok(taskService.preview(t));
    }

    /** 立即执行并推送（不管有没有触发阈值都推送一次）。会真的发消息到通道。 */
    @PostMapping("/api/metric-tasks/{id}/run")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<MetricTaskRun> runNow(@PathVariable Long id) {
        return R.ok(taskService.execute(editable(id), "manual"));
    }

    @GetMapping("/api/metric-tasks/{id}/runs")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<List<MetricTaskRun>> taskRuns(@PathVariable Long id, @RequestParam(defaultValue = "20") int limit) {
        MetricTask t = taskService.get(UserContext.spaceId(), id);
        return R.ok(taskService.runs(t.getId(), limit));
    }

    /** 别人建的任务：只有空间管理员（有「修改空间基础信息」权限）可以改 */
    private boolean canEdit(MetricTask t) {
        var perms = UserContext.perms();
        if (perms == null || !perms.contains(Perm.METRIC_EDIT)) return false;
        return t.getOwnerId() == null || t.getOwnerId().equals(UserContext.userId()) || perms.contains(Perm.SPACE_EDIT);
    }

    private MetricTask editable(Long id) {
        MetricTask t = taskService.get(UserContext.spaceId(), id);
        if (!canEdit(t)) throw new BizException(403, "这是别人建的任务，只有创建人或空间管理员可以修改");
        return t;
    }

    // ================================================================== 推送用的图表图片（公开）

    @GetMapping("/api/public/charts/{name}")
    public ResponseEntity<byte[]> chartImage(@PathVariable String name) throws Exception {
        if (!name.matches("^[A-Za-z0-9_-]{16,64}\\.png$")) return ResponseEntity.notFound().build();
        Path p = props.dataRoot().resolve("charts").resolve(name);
        if (!Files.isRegularFile(p)) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).cacheControl(CacheControl.maxAge(7, TimeUnit.DAYS))
                .body(Files.readAllBytes(p));
    }
}
