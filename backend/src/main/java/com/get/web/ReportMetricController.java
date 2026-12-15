package com.get.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.R;
import com.get.service.ReportMetricService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 报表里的指标图表（拖指标和维度搭柱状 / 折线 / 饼图、明细表、交叉表）。
 * 规范见 {@link ReportMetricService}：只能用派生 / 复合指标，同一组件里的指标必须是同一份数据，维度必须是这些指标都有的。
 */
@RestController
@RequestMapping("/api/report-metrics")
@RequiredArgsConstructor
@RequirePerm(Perm.FAVORITE_USE)
public class ReportMetricController {
    private final ReportMetricService service;

    /** 指标库：{metrics:[{id, code, name, type, unit, domain, caliber, data, dataLabel, dims:[{field, label}], usable, reason}], dateDim} */
    @GetMapping("/fields")
    public R<ObjectNode> fields() {
        return R.ok(service.fields(UserContext.spaceId()));
    }

    /** 取数（以当前用户身份经过数据过滤 Harness），请求和返回见 ReportMetricService.query */
    @PostMapping("/query")
    public R<ObjectNode> query(@RequestBody JsonNode body) {
        return R.ok(service.query(UserContext.spaceId(), body));
    }
}
