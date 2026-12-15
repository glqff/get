package com.get.auth;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 权限点定义。系统角色 owner/admin/member/guest，空间可自定义角色组合这些权限点。 */
public final class Perm {
    private Perm() {}

    public static final String CHAT_USE = "chat:use";
    public static final String CHAT_VIEW_ALL = "chat:view_all";
    public static final String FAVORITE_USE = "favorite:use";
    public static final String METRIC_VIEW = "metric:view";
    public static final String METRIC_EDIT = "metric:edit";
    public static final String DATASOURCE_VIEW = "datasource:view";
    public static final String DATASOURCE_EDIT = "datasource:edit";
    public static final String MEMORY_VIEW = "memory:view";
    public static final String MEMORY_EDIT = "memory:edit";
    public static final String HARNESS_VIEW = "harness:view";
    public static final String HARNESS_EDIT = "harness:edit";
    public static final String SKILL_VIEW = "skill:view";
    public static final String SKILL_EDIT = "skill:edit";
    public static final String EVAL_VIEW = "eval:view";
    public static final String EVAL_EDIT = "eval:edit";
    public static final String EVAL_ANNOTATE = "eval:annotate";
    public static final String RSI_RUN = "rsi:run";
    public static final String CHANNEL_VIEW = "channel:view";
    public static final String CHANNEL_EDIT = "channel:edit";
    public static final String FILE_VIEW = "file:view";
    public static final String FILE_EDIT = "file:edit";
    public static final String USAGE_VIEW = "usage:view";
    public static final String DATA_EXPORT = "data:export";
    public static final String DATA_SENSITIVE = "data:sensitive";
    public static final String SPACE_EDIT = "space:edit";
    public static final String SPACE_DELETE = "space:delete";
    public static final String MEMBER_MANAGE = "member:manage";
    public static final String MODEL_MANAGE = "model:manage";
    public static final String AGENT_EDIT = "agent:edit";

    /** 权限点 -> [分组, 中文说明]，前端角色编辑器使用 */
    public static final Map<String, String[]> ALL = new LinkedHashMap<>();
    static {
        ALL.put(CHAT_USE, new String[]{"问数", "使用智能问数"});
        ALL.put(CHAT_VIEW_ALL, new String[]{"问数", "查看空间内所有人的会话"});
        ALL.put(FAVORITE_USE, new String[]{"问数", "使用收藏夹与报表"});
        ALL.put(DATA_EXPORT, new String[]{"问数", "导出完整明细 CSV"});
        ALL.put(DATA_SENSITIVE, new String[]{"问数", "查看敏感字段明文（不脱敏）"});
        ALL.put(METRIC_VIEW, new String[]{"指标与数据", "查看指标元数据"});
        ALL.put(METRIC_EDIT, new String[]{"指标与数据", "登记/编辑指标"});
        ALL.put(DATASOURCE_VIEW, new String[]{"指标与数据", "查看 MCP 数据源"});
        ALL.put(DATASOURCE_EDIT, new String[]{"指标与数据", "管理 MCP 数据源"});
        ALL.put(MEMORY_VIEW, new String[]{"知识", "查看记忆库与向量检索"});
        ALL.put(MEMORY_EDIT, new String[]{"知识", "管理记忆库"});
        ALL.put(SKILL_VIEW, new String[]{"知识", "查看 Skills"});
        ALL.put(SKILL_EDIT, new String[]{"知识", "管理 Skills"});
        ALL.put(HARNESS_VIEW, new String[]{"知识", "查看数据过滤 Harness"});
        ALL.put(HARNESS_EDIT, new String[]{"知识", "管理数据过滤 Harness"});
        ALL.put(EVAL_VIEW, new String[]{"评测", "查看评测与人工审核"});
        ALL.put(EVAL_EDIT, new String[]{"评测", "管理评测任务与评测集"});
        ALL.put(EVAL_ANNOTATE, new String[]{"评测", "人工打标"});
        ALL.put(RSI_RUN, new String[]{"评测", "发起 RSI 自迭代"});
        ALL.put(CHANNEL_VIEW, new String[]{"运营", "查看消息通道"});
        ALL.put(CHANNEL_EDIT, new String[]{"运营", "管理消息通道 / 推送消息"});
        ALL.put(FILE_VIEW, new String[]{"运营", "查看文件中心"});
        ALL.put(FILE_EDIT, new String[]{"运营", "上传/删除文件"});
        ALL.put(USAGE_VIEW, new String[]{"运营", "查看用量"});
        ALL.put(SPACE_EDIT, new String[]{"空间配置", "修改空间基础信息"});
        ALL.put(SPACE_DELETE, new String[]{"空间配置", "删除空间"});
        ALL.put(MEMBER_MANAGE, new String[]{"空间配置", "成员与角色管理"});
        ALL.put(MODEL_MANAGE, new String[]{"空间配置", "模型管理"});
        ALL.put(AGENT_EDIT, new String[]{"空间配置", "Agent 配置"});
    }

    private static final List<String> VIEW_ALL = List.of(METRIC_VIEW, DATASOURCE_VIEW, MEMORY_VIEW, SKILL_VIEW,
            HARNESS_VIEW, EVAL_VIEW, CHANNEL_VIEW, FILE_VIEW, USAGE_VIEW);

    public static Set<String> ownerPerms() {
        return Set.copyOf(ALL.keySet());
    }

    public static Set<String> adminPerms() {
        Set<String> s = new HashSet<>(ALL.keySet());
        s.remove(SPACE_DELETE);
        return s;
    }

    /** 成员：可问数、维护指标/记忆/Skill、做评测与打标；不可管理数据源、Harness、成员、模型 */
    public static Set<String> memberPerms() {
        Set<String> s = new HashSet<>(VIEW_ALL);
        s.addAll(List.of(CHAT_USE, FAVORITE_USE, DATA_EXPORT, METRIC_EDIT, MEMORY_EDIT, SKILL_EDIT,
                EVAL_EDIT, EVAL_ANNOTATE, FILE_EDIT));
        return s;
    }

    /** 访客：只读 + 问数，不能导出明细、敏感字段脱敏 */
    public static Set<String> guestPerms() {
        Set<String> s = new HashSet<>(VIEW_ALL);
        s.addAll(List.of(CHAT_USE, FAVORITE_USE));
        return s;
    }
}
