package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.common.Json;
import com.get.entity.BiEntities.HarnessRule;
import com.get.mapper.Mappers.HarnessRuleMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * 数据过滤 Harness：问数链路在「生成 SQL」之前先过滤（用户筛选条件归一、行级权限、时间范围、敏感字段），
 * 生成 SQL 后再校验/改写，通过后才查询。这里负责规则的装配，真正的 SQL 解析与改写在执行器（sqlglot）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HarnessService {
    private final HarnessRuleMapper ruleMapper;

    public List<HarnessRule> list(String spaceId) {
        return ruleMapper.selectList(new LambdaQueryWrapper<HarnessRule>()
                .eq(HarnessRule::getSpaceId, spaceId).orderByAsc(HarnessRule::getPriority).orderByAsc(HarnessRule::getId));
    }

    /** 对某个用户生效的规则集（按 scope 过滤），以及是否可看敏感字段明文、是否可导出明细 */
    public ObjectNode payload(String spaceId, Long userId, String roleCode, Set<String> perms) {
        ArrayNode rules = Json.arr();
        for (HarnessRule r : list(spaceId)) {
            if (!Boolean.TRUE.equals(r.getEnabled()) || !inScope(r, userId, roleCode)) continue;
            ObjectNode o = Json.obj();
            o.put("id", r.getId());
            o.put("name", r.getName());
            o.put("rule_type", r.getRuleType());
            o.put("table_pattern", r.getTablePattern() == null ? "" : r.getTablePattern());
            o.set("config", r.getConfig() == null ? Json.obj() : r.getConfig());
            o.put("priority", r.getPriority());
            rules.add(o);
        }
        ObjectNode p = Json.obj();
        p.set("rules", rules);
        p.put("sensitive", perms != null && perms.contains(Perm.DATA_SENSITIVE));
        p.put("export", perms != null && perms.contains(Perm.DATA_EXPORT));
        return p;
    }

    private boolean inScope(HarnessRule r, Long userId, String roleCode) {
        String type = r.getScopeType() == null ? "space" : r.getScopeType();
        if ("space".equals(type)) return true;
        List<String> refs = r.getScopeRef() == null ? List.of() : Arrays.stream(r.getScopeRef().split("[,，\\s]+")).filter(s -> !s.isBlank()).toList();
        if ("role".equals(type)) return roleCode != null && refs.contains(roleCode);
        if ("user".equals(type)) return userId != null && refs.contains(String.valueOf(userId));
        return false;
    }

    @EventListener
    public void onSpaceCreated(SpaceCreatedEvent e) {
        try {
            seedDefaults(e.spaceId(), e.ownerId());
        } catch (Exception ex) {
            log.warn("seed harness rules failed: {}", ex.getMessage());
        }
    }

    public void seedDefaults(String spaceId, Long userId) {
        if (ruleMapper.selectCount(new LambdaQueryWrapper<HarnessRule>().eq(HarnessRule::getSpaceId, spaceId)) > 0) return;
        insert(spaceId, userId, 10, "行数上限", "明细页面最多展示 200 行，完整结果导出为 CSV（上限 10 万行）", "row_limit",
                Json.obj().put("preview", 200).put("export", 100000));
        ObjectNode time = Json.obj().put("defaultDays", 30).put("maxDays", 366);
        time.set("exemptTables", Json.arr().add("dim_*"));
        insert(spaceId, userId, 20, "强制时间过滤", "带时间/分区字段的事实表必须有时间过滤；用户没说时间时默认最近 30 天，避免全表扫描。维表（dim_*）不按问题的时间范围过滤", "time_filter", time);
        insert(spaceId, userId, 30, "跨表分段查询", "跨表问题不做 JOIN：先查 A 表，再用结果去查 B 表，最后在内存中合并", "join_policy",
                Json.obj().put("mode", "segmented"));
        ObjectNode mask = Json.obj();
        mask.set("patterns", Json.arr().add("*mobile*").add("*idcard*").add("bank_account").add("*email*"));
        mask.put("exemptPerm", Perm.DATA_SENSITIVE);
        insert(spaceId, userId, 40, "敏感字段脱敏", "手机号、证件号、银行账号、邮箱在结果与 CSV 中打码；拥有「查看敏感字段明文」权限的角色除外", "column_mask", mask);
        insert(spaceId, userId, 50, "记忆过滤", "记忆进入提示词前先过滤：相似度阈值、条数与长度上限、人工记忆优先、同源去重", "memory_filter",
                Json.obj().put("minScore", 0.45).put("topK", 8).put("maxChars", 6000).put("humanFirst", true));
    }

    private void insert(String spaceId, Long userId, int priority, String name, String desc, String type, ObjectNode config) {
        HarnessRule r = new HarnessRule();
        r.setSpaceId(spaceId);
        r.setName(name);
        r.setDescription(desc);
        r.setRuleType(type);
        r.setScopeType("space");
        r.setConfig(config);
        r.setPriority(priority);
        r.setEnabled(true);
        r.setIsSystem(true);
        r.setCreatedBy(userId);
        ruleMapper.insert(r);
    }
}
