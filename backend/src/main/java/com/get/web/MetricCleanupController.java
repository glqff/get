package com.get.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.Json;
import com.get.common.R;
import com.get.entity.BiEntities.MetricDef;
import com.get.service.MetricCleanupService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/**
 * 低频指标自动清理（/api/metric-cleanup/**）：长期没人用的指标标记待清理 → 宽限期 → 回收站 → 彻底删除。
 * 可以按指标域单独设置（或整个域不参与）；白名单里的指标不参与清理和指标治理。
 * 参数 domain：不传 = 全部指标域，传空串 = 未分域的指标。
 * 查看要 metric:view；改设置、执行、白名单、清理、恢复、彻底删除要 metric:edit。
 */
@RestController
@RequiredArgsConstructor
public class MetricCleanupController {
    private final MetricCleanupService cleanup;

    /** 设置、统计、待清理列表、闲置排行、白名单、回收站、各指标域的规则和汇总、最近的清理记录；domain 只看一个指标域 */
    @GetMapping("/api/metric-cleanup")
    @RequirePerm(Perm.METRIC_VIEW)
    public R<ObjectNode> overview(@RequestParam(required = false) String domain) {
        return R.ok(cleanup.overview(UserContext.spaceId(), scope(domain)));
    }

    private static String scope(String domain) {
        return domain == null ? null : MetricCleanupService.domainKey(domain);
    }

    @PutMapping("/api/metric-cleanup/config")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<JsonNode> saveConfig(@RequestBody JsonNode b) {
        return R.ok(Json.tree(cleanup.saveConfig(UserContext.spaceId(), b, UserContext.userId())));
    }

    /** 立即检查：dryRun=true 只预览会发生什么；false 时真的标记 / 移进回收站 / 彻底删除到期的；domain 只检查一个指标域 */
    @PostMapping("/api/metric-cleanup/run")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<ObjectNode> run(@RequestParam(defaultValue = "true") boolean dryRun, @RequestParam(required = false) String domain) {
        return R.ok(cleanup.run(UserContext.spaceId(), "manual", dryRun, UserContext.userId(), scope(domain)));
    }

    /** 按指标域单独设置：body {domain, enabled, idleDays, graceDays, retentionDays}，天数为空 = 跟空间默认 */
    @PutMapping("/api/metric-cleanup/domain-rules")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<JsonNode> saveRule(@RequestBody JsonNode b) {
        return R.ok(Json.tree(cleanup.saveRule(UserContext.spaceId(), b, UserContext.userId())));
    }

    /** 去掉某个指标域的单独设置（回到跟默认）；domain 传空串 = 未分域 */
    @DeleteMapping("/api/metric-cleanup/domain-rules")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<Void> removeRule(@RequestParam String domain) {
        cleanup.removeRule(UserContext.spaceId(), domain, UserContext.userId());
        return R.ok();
    }

    /** 加入白名单：body {metricIds: [..], reason}；已在白名单的跳过，返回 {added, skipped} */
    @PostMapping("/api/metric-cleanup/whitelist")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<ObjectNode> addWhitelist(@RequestBody JsonNode b) {
        List<Long> ids = new ArrayList<>();
        for (JsonNode x : b.path("metricIds")) if (x.asLong(0) > 0) ids.add(x.asLong());
        return R.ok(cleanup.whitelistAdd(UserContext.spaceId(), ids, b.path("reason").asText(null), UserContext.userId()));
    }

    /** 移出白名单 */
    @DeleteMapping("/api/metric-cleanup/whitelist/{id}")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<Void> removeWhitelist(@PathVariable Long id) {
        cleanup.whitelistRemove(UserContext.spaceId(), id, UserContext.userId());
        return R.ok();
    }

    /** 还要用：重新计时，取消待清理标记 */
    @PostMapping("/api/metric-cleanup/metrics/{id}/keep")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<Void> keep(@PathVariable Long id) {
        cleanup.keepUsing(UserContext.spaceId(), id, UserContext.userId());
        return R.ok();
    }

    /** 旧接口：长期保留 / 取消 = 加入 / 移出白名单。body {on: true|false, reason} */
    @PostMapping("/api/metric-cleanup/metrics/{id}/pin")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<Void> pin(@PathVariable Long id, @RequestBody(required = false) JsonNode b) {
        cleanup.pin(UserContext.spaceId(), id, b == null || b.path("on").asBoolean(true), b == null ? null : b.path("reason").asText(null), UserContext.userId());
        return R.ok();
    }

    /** 立即移进回收站 */
    @PostMapping("/api/metric-cleanup/metrics/{id}/recycle")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<Void> recycle(@PathVariable Long id) {
        cleanup.recycleNow(UserContext.spaceId(), id, UserContext.userId());
        return R.ok();
    }

    /** 从回收站恢复，返回恢复后的指标（id 是新的） */
    @PostMapping("/api/metric-cleanup/recycle/{id}/restore")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<MetricDef> restore(@PathVariable Long id) {
        return R.ok(cleanup.restore(UserContext.spaceId(), id, UserContext.userId()));
    }

    /** 从回收站彻底删除（不可恢复） */
    @DeleteMapping("/api/metric-cleanup/recycle/{id}")
    @RequirePerm(Perm.METRIC_EDIT)
    public R<Void> purge(@PathVariable Long id) {
        cleanup.purgeNow(UserContext.spaceId(), id, UserContext.userId());
        return R.ok();
    }
}
