package com.get.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.Json;
import com.get.common.R;
import com.get.service.MetricMvService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 指标物化加速（/api/metric-mv/**）：读 OLAP 表的指标自动建异步物化视图，查询由引擎透明改写。
 * 查看要 metric:view；建 / 重建 / 刷新 / 验证 / 关闭 / 改设置要 metric:edit（验证会在数据源上跑查询）。
 */
@RestController
@RequiredArgsConstructor
public class MetricMvController {
    private final MetricMvService mvService;

    /** 设置 + 每个指标的数据源与加速摘要（指标列表用） */
    @GetMapping("/api/metric-mv")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<ObjectNode> list() {
        String spaceId = UserContext.spaceId();
        ObjectNode o = Json.obj();
        o.set("config", Json.tree(mvService.config(spaceId)));
        o.set("items", MetricMvService.toArray(mvService.summaries(spaceId)));
        return R.ok(o);
    }

    @PutMapping("/api/metric-mv/config")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<JsonNode> saveConfig(@RequestBody JsonNode b) {
        return R.ok(Json.tree(mvService.saveConfig(UserContext.spaceId(), b, UserContext.userId())));
    }

    /** 一个指标的加速详情；live=true 时顺带查一次视图的实时状态 */
    @GetMapping("/api/metric-mv/{metricId}")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<ObjectNode> detail(@PathVariable Long metricId, @RequestParam(defaultValue = "true") boolean live) {
        return R.ok(mvService.detail(UserContext.spaceId(), metricId, live));
    }

    /** 预览方案（不建）：body 可带 dims（手选维度）、refresh */
    @PostMapping("/api/metric-mv/{metricId}/plan")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<JsonNode> plan(@PathVariable Long metricId, @RequestBody(required = false) JsonNode b) {
        return R.ok(mvService.preview(UserContext.spaceId(), metricId, b == null ? Json.obj() : b));
    }

    /** 建 / 重建：body 可带 dims（不传 = 沿用；空数组 = 自动挑选）、refresh */
    @PostMapping("/api/metric-mv/{metricId}/build")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<ObjectNode> build(@PathVariable Long metricId, @RequestBody(required = false) JsonNode b) {
        String spaceId = UserContext.spaceId();
        mvService.rebuild(spaceId, metricId, b == null ? Json.obj() : b, UserContext.userId());
        return R.ok(mvService.detail(spaceId, metricId, false));
    }

    @PostMapping("/api/metric-mv/{metricId}/refresh")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<ObjectNode> refresh(@PathVariable Long metricId, @RequestParam(defaultValue = "false") boolean complete) {
        String spaceId = UserContext.spaceId();
        mvService.refresh(spaceId, metricId, complete);
        return R.ok(mvService.detail(spaceId, metricId, false));
    }

    /** 验证：EXPLAIN 看是否命中改写，开 / 关改写对比耗时并核对结果 */
    @PostMapping("/api/metric-mv/{metricId}/verify")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<ObjectNode> verify(@PathVariable Long metricId) {
        String spaceId = UserContext.spaceId();
        mvService.verify(spaceId, metricId);
        return R.ok(mvService.detail(spaceId, metricId, false));
    }

    /** 关闭加速：删掉视图，之后口径变化也不自动重建（点「建物化视图」可重新开启） */
    @DeleteMapping("/api/metric-mv/{metricId}")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<ObjectNode> off(@PathVariable Long metricId) {
        String spaceId = UserContext.spaceId();
        mvService.turnOff(spaceId, metricId, UserContext.userId());
        return R.ok(mvService.detail(spaceId, metricId, false));
    }

    /** 给所有能加速、还没有视图的指标建（手动关闭的除外），在后台排队执行 */
    @PostMapping("/api/metric-mv/build-all")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<ObjectNode> buildAll() {
        int n = mvService.buildAll(UserContext.spaceId(), UserContext.userId());
        return R.ok(Json.obj().put("queued", n));
    }
}
