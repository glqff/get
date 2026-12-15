package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.PluginEntities.Skill;
import com.get.entity.PluginEntities.SkillVersion;
import com.get.mapper.Mappers.SkillMapper;
import com.get.mapper.Mappers.SkillVersionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Skill：可插拔的分析方法说明（SKILL.md）。问数主 Agent 按向量相似度 / 触发词挑选相关 Skill，
 * 把正文注入「生成查询计划」和「分析建议」两步的提示词。修改正文会生成新版本。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SkillService {
    private final SkillMapper skillMapper;
    private final SkillVersionMapper versionMapper;
    private final IndexService indexService;
    private final Storage storage;

    /** 新建/修改入参；修改时 null 字段表示不改 */
    public record SkillInput(String name, String description, String category, List<String> tags,
                             List<String> triggerWords, String content) {}

    // ------------------------------------------------------------------ 查询

    public Skill get(String spaceId, String id) {
        Skill s = id == null ? null : skillMapper.selectById(id);
        if (s == null || !s.getSpaceId().equals(spaceId)) throw BizException.notFound("Skill");
        return s;
    }

    public Skill byName(String spaceId, String name) {
        return skillMapper.selectOne(new LambdaQueryWrapper<Skill>()
                .eq(Skill::getSpaceId, spaceId).eq(Skill::getName, name).last("limit 1"));
    }

    public List<Skill> list(String spaceId, String q) {
        LambdaQueryWrapper<Skill> w = new LambdaQueryWrapper<Skill>().eq(Skill::getSpaceId, spaceId);
        String kw = q == null ? "" : q.trim();
        if (!kw.isEmpty()) w.and(x -> x.like(Skill::getName, kw).or().like(Skill::getDescription, kw).or().like(Skill::getCategory, kw));
        return skillMapper.selectList(w.orderByDesc(Skill::getBuiltin).orderByAsc(Skill::getCreatedAt));
    }

    /** 当前版本的 SKILL.md 正文 */
    public String content(Skill s) {
        SkillVersion v = versionMapper.selectOne(new LambdaQueryWrapper<SkillVersion>()
                .eq(SkillVersion::getSkillId, s.getId()).eq(SkillVersion::getVersion, s.getCurrentVersion()).last("limit 1"));
        return v == null || v.getContent() == null ? "" : v.getContent();
    }

    public List<SkillVersion> versions(String skillId) {
        return versionMapper.selectList(new LambdaQueryWrapper<SkillVersion>()
                .eq(SkillVersion::getSkillId, skillId).orderByDesc(SkillVersion::getId));
    }

    // ------------------------------------------------------------------ 写入

    public Skill create(String spaceId, Long userId, SkillInput in, boolean builtin) {
        Skill s = insert(spaceId, userId, in, builtin);
        indexService.indexSkill(s, in.content());
        return s;
    }

    /** 只落库（Skill + 首个版本），不做向量化 */
    private Skill insert(String spaceId, Long userId, SkillInput in, boolean builtin) {
        String name = checkName(in.name());
        BizException.check(in.content() != null && !in.content().isBlank(), "Skill 正文（SKILL.md）不能为空");
        BizException.check(byName(spaceId, name) == null, "Skill 名称已存在: " + name);
        Skill s = new Skill();
        s.setId(Json.uuid());
        s.setSpaceId(spaceId);
        s.setName(name);
        s.setDescription(in.description() == null ? "" : in.description().trim());
        s.setCategory(in.category() == null || in.category().isBlank() ? null : in.category().trim());
        s.setTags(Json.arr(clean(in.tags())));
        s.setTriggerWords(Json.arr(clean(in.triggerWords())));
        s.setAuthorId(userId);
        s.setCurrentVersion("1.0.0");
        s.setCallCount(0);
        s.setEnabled(true);
        s.setBuiltin(builtin);
        s.setStatus("active");
        s.setIndexStatus("pending");
        skillMapper.insert(s);
        saveVersion(s, "1.0.0", in.content(), userId, null);
        return s;
    }

    /** 更新元信息；content 有变化时生成新版本（patch +1） */
    public Skill update(Skill s, SkillInput in, Long userId) {
        if (in.name() != null && !in.name().isBlank() && !in.name().trim().equals(s.getName())) {
            String name = checkName(in.name());
            BizException.check(byName(s.getSpaceId(), name) == null, "Skill 名称已存在: " + name);
            s.setName(name);
        }
        if (in.description() != null) s.setDescription(in.description().trim());
        if (in.category() != null) s.setCategory(in.category().trim());
        if (in.tags() != null) s.setTags(Json.arr(clean(in.tags())));
        if (in.triggerWords() != null) s.setTriggerWords(Json.arr(clean(in.triggerWords())));
        String content = content(s);
        if (in.content() != null && !in.content().equals(content)) {
            BizException.check(!in.content().isBlank(), "Skill 正文（SKILL.md）不能为空");
            String v = nextVersion(s.getCurrentVersion());
            saveVersion(s, v, in.content(), userId, null);
            s.setCurrentVersion(v);
            content = in.content();
        }
        skillMapper.updateById(s);
        indexService.indexSkill(s, content);
        return s;
    }

    public Skill setEnabled(Skill s, boolean enabled) {
        s.setEnabled(enabled);
        skillMapper.updateById(s);
        indexService.indexSkill(s, content(s));
        return s;
    }

    public void delete(Skill s) {
        indexService.deleteSkill(s);
        for (SkillVersion v : versions(s.getId())) {
            if (v.getDirPath() != null && !v.getDirPath().isBlank()) {
                try {
                    Storage.deleteRecursively(storage.abs(v.getDirPath()));
                } catch (Exception ignored) {
                }
            }
        }
        versionMapper.delete(new LambdaQueryWrapper<SkillVersion>().eq(SkillVersion::getSkillId, s.getId()));
        skillMapper.deleteById(s.getId());
    }

    /**
     * 上传导入（.md 或 zip 包）：同名 Skill 已存在则追加新版本，否则新建。
     * files 为包内文件（相对路径 → 内容，含 SKILL.md），可为空。
     */
    public Skill importPackage(String spaceId, Long userId, String name, String description, List<String> triggerWords,
                               String content, Map<String, byte[]> files) {
        String n = checkName(name);
        BizException.check(content != null && !content.isBlank(), "SKILL.md 内容为空");
        if (files != null) {
            // 落库前先校验包内路径，越界路径（zip slip）直接拒绝
            Path probe = storage.skillDir(spaceId, n, "_check");
            for (String k : files.keySet()) Storage.within(probe, k);
        }
        Skill s = byName(spaceId, n);
        if (s == null) {
            s = new Skill();
            s.setId(Json.uuid());
            s.setSpaceId(spaceId);
            s.setName(n);
            s.setDescription(description == null ? "" : description.trim());
            s.setTags(Json.arr());
            s.setTriggerWords(Json.arr(clean(triggerWords)));
            s.setAuthorId(userId);
            s.setCurrentVersion("1.0.0");
            s.setCallCount(0);
            s.setEnabled(true);
            s.setBuiltin(false);
            s.setStatus("active");
            s.setIndexStatus("pending");
            skillMapper.insert(s);
            saveVersion(s, "1.0.0", content, userId, files);
        } else {
            String v = nextVersion(s.getCurrentVersion());
            saveVersion(s, v, content, userId, files);
            s.setCurrentVersion(v);
            if (description != null && !description.isBlank()) s.setDescription(description.trim());
            if (triggerWords != null && !triggerWords.isEmpty()) s.setTriggerWords(Json.arr(clean(triggerWords)));
            s.setStatus("active");
            skillMapper.updateById(s);
        }
        indexService.indexSkill(s, content);
        return s;
    }

    /** 写一个版本：正文入库，同时把 SKILL.md（及包内其他文件）落到 data/skills/<space>/<skill>/<version>/ */
    private void saveVersion(Skill s, String version, String content, Long userId, Map<String, byte[]> files) {
        byte[] md = content.getBytes(StandardCharsets.UTF_8);
        Map<String, byte[]> all = new LinkedHashMap<>();
        if (files != null) all.putAll(files);
        all.keySet().removeIf(k -> k.equalsIgnoreCase("SKILL.md"));
        all.put("SKILL.md", md);

        String dirPath = null;
        long total = 0;
        try {
            Path dir = storage.skillDir(s.getSpaceId(), s.getName(), version);
            Storage.deleteRecursively(dir);
            Files.createDirectories(dir);
            for (Map.Entry<String, byte[]> e : all.entrySet()) {
                // within() 会拒绝 ../ 之类越界路径（zip slip）
                Path f = Storage.within(dir, e.getKey());
                Files.createDirectories(f.getParent());
                Files.write(f, e.getValue());
                total += e.getValue().length;
            }
            dirPath = storage.rel(dir);
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.warn("write skill files failed: {}", e.getMessage());
            total = md.length;
        }
        SkillVersion v = new SkillVersion();
        v.setSkillId(s.getId());
        v.setVersion(version);
        v.setContent(content);
        v.setDirPath(dirPath);
        v.setFileCount(all.size());
        v.setTotalSize(total);
        v.setCreatedBy(userId);
        versionMapper.insert(v);
    }

    // ------------------------------------------------------------------ 给执行链路用

    /** 已启用的 Skill：[{id, name, description, trigger_words:[...], content}] */
    public ArrayNode enabledForExecutor(String spaceId) {
        ArrayNode out = Json.arr();
        List<Skill> skills = skillMapper.selectList(new LambdaQueryWrapper<Skill>()
                .eq(Skill::getSpaceId, spaceId).eq(Skill::getEnabled, true).eq(Skill::getStatus, "active")
                .orderByAsc(Skill::getCreatedAt));
        if (skills.isEmpty()) return out;
        Map<String, String> contents = new HashMap<>();
        for (SkillVersion v : versionMapper.selectList(new LambdaQueryWrapper<SkillVersion>()
                .in(SkillVersion::getSkillId, skills.stream().map(Skill::getId).toList()))) {
            contents.put(v.getSkillId() + "@" + v.getVersion(), v.getContent());
        }
        for (Skill s : skills) {
            String content = contents.get(s.getId() + "@" + s.getCurrentVersion());
            if (content == null || content.isBlank()) continue;
            ObjectNode o = Json.obj();
            o.put("id", s.getId());
            o.put("name", s.getName());
            o.put("description", s.getDescription() == null ? "" : s.getDescription());
            o.set("trigger_words", s.getTriggerWords() != null && s.getTriggerWords().isArray() ? s.getTriggerWords() : Json.arr());
            o.put("content", content);
            out.add(o);
        }
        return out;
    }

    /** 问数回合用到了哪些 Skill，就给它们的调用次数 +1 */
    public void incrementCalls(String spaceId, Collection<String> names) {
        if (spaceId == null || names == null || names.isEmpty()) return;
        try {
            skillMapper.update(null, new LambdaUpdateWrapper<Skill>().eq(Skill::getSpaceId, spaceId)
                    .in(Skill::getName, names).setSql("call_count = call_count + 1"));
        } catch (Exception e) {
            log.warn("increment skill calls failed: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 内置 Skill

    @EventListener
    public void onSpaceCreated(SpaceCreatedEvent e) {
        try {
            seedBuiltin(e.spaceId(), e.ownerId());
        } catch (Exception ex) {
            log.warn("seed builtin skills failed: {}", ex.getMessage());
        }
    }

    /**
     * 写入内置 Skill。落库同步完成；向量化放到后台线程（首次 embedding 需要加载模型，不能拖慢注册 / 建空间）。
     * 即使向量化失败，问数时仍会把已启用的 Skill 全量交给执行器按触发词匹配。
     */
    public void seedBuiltin(String spaceId, Long userId) {
        List<Skill> created = new ArrayList<>();
        for (Builtin b : BUILTINS) {
            if (byName(spaceId, b.name()) != null) continue;
            try {
                created.add(insert(spaceId, userId,
                        new SkillInput(b.name(), b.description(), "分析方法", List.of("内置"), b.triggers(), b.content()), true));
            } catch (Exception ex) {
                log.warn("seed builtin skill {} failed: {}", b.name(), ex.getMessage());
            }
        }
        if (created.isEmpty()) return;
        Thread t = new Thread(() -> {
            for (Skill s : created) {
                try {
                    indexService.indexSkill(s, content(s));
                } catch (Exception ex) {
                    log.warn("index builtin skill {} failed: {}", s.getName(), ex.getMessage());
                }
            }
        }, "skill-seed-index");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ 辅助

    private static String checkName(String name) {
        BizException.check(name != null && !name.isBlank(), "Skill 名称不能为空");
        String n = name.trim();
        BizException.check(n.length() <= 128, "Skill 名称最长 128 个字符");
        BizException.check(!n.contains("/") && !n.contains("\\") && !n.contains(".."), "Skill 名称不能包含 / \\ 或 ..");
        return n;
    }

    private static List<String> clean(List<String> items) {
        if (items == null) return List.of();
        return items.stream().filter(x -> x != null && !x.isBlank()).map(String::trim).distinct().limit(50).toList();
    }

    /** 1.0.3 -> 1.0.4；无法解析时在末尾追加 .1 */
    static String nextVersion(String v) {
        if (v == null || v.isBlank()) return "1.0.0";
        String[] parts = v.trim().split("\\.");
        try {
            int last = Integer.parseInt(parts[parts.length - 1]);
            parts[parts.length - 1] = String.valueOf(last + 1);
            String next = String.join(".", parts);
            return next.length() <= 32 ? next : "1.0.0";
        } catch (NumberFormatException e) {
            String next = v.trim() + ".1";
            return next.length() <= 32 ? next : "1.0.0";
        }
    }

    /** 解析 SKILL.md 开头的 frontmatter（--- 包裹的 key: value），取 name / description 等 */
    public static Map<String, String> frontmatter(String md) {
        Map<String, String> m = new LinkedHashMap<>();
        if (md == null) return m;
        String s = md.startsWith("﻿") ? md.substring(1) : md;
        s = s.replace("\r\n", "\n");
        if (!s.startsWith("---")) return m;
        int end = s.indexOf("\n---", 3);
        if (end < 0) return m;
        for (String line : s.substring(3, end).split("\n")) {
            int i = line.indexOf(':');
            if (i <= 0) continue;
            String k = line.substring(0, i).trim();
            String v = line.substring(i + 1).trim();
            if (v.length() >= 2 && ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'")))) {
                v = v.substring(1, v.length() - 1);
            }
            if (!k.isEmpty() && !v.isEmpty()) m.put(k, v);
        }
        return m;
    }

    private record Builtin(String name, String description, List<String> triggers, String content) {}

    private static final List<Builtin> BUILTINS = List.of(
            new Builtin("帕累托分析",
                    "当用户想找出贡献最大的少数对象（头部商家、品类、原因、类型等），看集中度、二八分布或累计占比时使用。",
                    List.of("帕累托", "二八", "头部", "长尾", "集中度", "累计占比", "主要来源", "主要原因"),
                    """
                    # 帕累托分析（二八分析）

                    ## 何时使用
                    - 用户想知道“哪些少数对象贡献了大部分结果”：头部商家 / 品类 / 工单类型 / 退款原因的占比、TOP N、集中度。
                    - 问题里出现：帕累托、二八、头部、长尾、集中度、累计占比、主要来源、主要原因。

                    ## 需要哪些查询
                    1. **分布查询（必需）**：按用户指定的维度对指标做聚合，按指标值**降序**排列，最多取前 30 个维度值。
                       用户没指定维度时，选一个业务含义明确、取值个数在 5~50 之间的维度（如类目、类型、来源、商家）。
                    2. **总量查询（必需）**：同一筛选条件下的指标总量，用来计算占比。
                       指标不可加（去重数、比率）时，占比用“各维度值 / 总量”逐项计算，不要把分项相加当总量。
                    3. 时间范围超过 1 天时，可以再加一条按天趋势，帮助判断头部是否稳定。
                    - 维度值为空（NULL / 空串）单独归为“未知”，不要丢弃。

                    ## 如何计算与解读
                    - 每个维度值：占比 = 值 / 总量；累计占比 = 按降序依次累加。
                    - 找到累计占比首次达到 80% 的位置：前 K 个维度值贡献了 80%，K / 维度值总数就是集中度。
                    - K 很小（不到 20% 的维度值贡献了 80% 以上）说明高度集中，优先盯住头部；分布平缓说明没有明显主因，应换一个维度再看。
                    - 留意“第一名远高于第二名”以及头部里是否出现了新对象。

                    ## 输出要求
                    - 图表首选帕累托图（柱 = 指标值降序，线 = 累计占比），其次柱状图 / 饼图。
                    - 结论先给一句话：“前 K 个 XX 贡献了 N% 的 YY”。
                    - 建议围绕头部对象给出 2~3 条可执行动作，并指出下一步值得下钻的维度。
                    - 样本太少（维度值不足 3 个或总量很小）时要说明结论不稳定。
                    """),
            new Builtin("同比环比分析",
                    "当用户问指标比上一周期或去年同期涨了还是跌了、增长率是多少、变化幅度有多大时使用。",
                    List.of("同比", "环比", "较上期", "比上周", "比上月", "增长率", "涨跌", "变化幅度"),
                    """
                    # 同比环比分析

                    ## 何时使用
                    - 用户问“涨了还是跌了”“比上周 / 上月 / 去年同期怎么样”“增长率是多少”。
                    - 问题里出现：同比、环比、较上期、对比、增长、下降、变化幅度。

                    ## 口径约定
                    - **环比**：与紧邻的上一个等长周期比较。本期是最近 7 天，上期就是再往前的 7 天；本期是某个自然月，上期就是上一个自然月。
                    - **同比**：与去年同一时段比较；按周对比时要对齐星期。
                    - 增长率 = (本期 − 上期) / 上期；上期为 0 或没有数据时不要计算增长率，直接说明“上期无数据”。
                    - 比率类指标（转化率、退款率）用**百分点差**表达变化，除非用户明确要求，否则不要再算“比率的增长率”。
                    - 本期尚未结束（如“本月”还没过完）时，对比期要取相同天数，并在说明中写明。

                    ## 需要哪些查询
                    1. 本期指标值：总量，时间范围超过 1 天时再加按天趋势。
                    2. 对比期指标值：与本期完全相同的筛选条件，只改时间范围。用户只问环比或同比其中一种，就只查那一种。
                    3. 需要解释变化时，再按 1 个主要维度分别取本期与对比期的分布，计算各维度值的变化量。
                    - 两期查询必须使用同一指标口径、同一张表、同样的去重方式。

                    ## 如何解读
                    - 先看方向和幅度，再对照按天趋势判断是否在正常波动范围内。
                    - 给维度排序时用变化量而不是变化率：贡献最大的维度值最值得关注。
                    - 注意节假日、大促、数据延迟（最近一天数据不全）造成的假波动。

                    ## 输出要求
                    - 结论格式：“本期 A，上期 B，环比 +x%（+Δ）”。
                    - 指标卡给出本期值、对比期值、差值、增长率。
                    - 图表首选折线图（两期对齐叠加）或柱状图（两期并列）。
                    - 数据不完整或对比期缺失时必须明确写出，不要给出看似精确的结论。
                    """),
            new Builtin("指标异动归因",
                    "当用户问指标为什么上涨或下跌、哪里出了问题、想定位异常波动的原因并按维度下钻拆解时使用。",
                    List.of("为什么", "原因", "归因", "异动", "异常", "波动", "下钻", "拆解", "定位"),
                    """
                    # 指标异动归因

                    ## 何时使用
                    - 用户问“为什么涨了 / 跌了”“哪里出了问题”“原因是什么”“帮我分析一下这个异常”。
                    - 问题里出现：为什么、原因、归因、异动、异常、波动、下钻、拆解、定位。

                    ## 分析步骤
                    1. **确认异动**：取指标在异动期与基准期（默认是紧邻的上一个等长周期）的值，计算变化量与变化率；
                       变化很小（如变化率绝对值不到 3%）时先说明“波动不明显”。
                    2. **选择下钻维度**：从指标登记的维度里选 2~4 个业务含义明确、取值个数适中的维度（类目、来源、类型、地区、商家类型等），
                       每个维度单独一条查询，不要把多个维度交叉在一起。
                    3. **计算贡献度**：对每个维度值，贡献量 = 异动期值 − 基准期值，贡献度 = 贡献量 / 总变化量，按贡献量绝对值降序。
                    4. **定位主因**：贡献度最高且方向与总体一致的维度值就是主因；某个维度下各取值变化都很均匀，说明它不是原因，换下一个维度。
                    5. 比率类指标（如退款率 = 退款单 / 支付单）要把分子、分母拆开看：是分子变多、分母变少，还是结构变化。

                    ## 需要哪些查询
                    - 总量对比：异动期与基准期各一条，或用条件聚合在一条 SQL 里同时取两期。
                    - 每个下钻维度一条：按维度分组，同时输出两期的值，取变化量最大的前 20 个。
                    - 涉及多张表时分段查询：先查事实表拿到主键或维度值，再去另一张表补充属性，不要跨表关联。

                    ## 输出要求
                    - 开头一句话结论：“XX 下降主要来自 A 维度的 B（贡献约 60%）”。
                    - 用柱状图或表格展示各维度值的两期对比与贡献度，总体变化用折线图。
                    - 区分“数据能证明的事实”和“可能的业务原因”，后者必须标注为推测、待确认。
                    - 给出 2~3 条下一步动作：继续下钻的维度、需要核实的明细、建议联系的业务方。
                    - 找不到明显主因时如实说明，并列出已经排除的维度。
                    """),
            new Builtin("趋势预测",
                    "当用户想知道指标接下来会怎样、预计能到多少、按当前趋势月底能完成多少时使用。",
                    List.of("预测", "预估", "预计", "走势", "未来", "月底能到", "还差多少"),
                    """
                    # 趋势预测

                    ## 何时使用
                    - 用户想知道“接下来会怎样”“预计多少”“按这个趋势月底能到多少”。
                    - 问题里出现：预测、预估、预计、走势、未来、月底能到多少、还差多少。

                    ## 需要哪些查询
                    1. **历史序列（必需）**：按天（或按周）聚合的指标值；历史长度至少是预测长度的 3 倍，且不少于 14 个点，默认取最近 30 天。
                    2. 最近一天的数据可能不完整：最后一个点明显偏低时，在说明里指出，并在预测时剔除。
                    3. 需要估算目标完成度时，再取本周期（如本月）到目前为止的累计值。

                    ## 预测方法（按数据情况选择，并写明用的是哪一种）
                    - **移动平均**：序列平稳、没有明显趋势时，用最近 7 天的均值作为未来每天的预测值。
                    - **线性趋势**：序列有稳定的上升或下降趋势时，用最近 14~30 天做线性外推。
                    - **周内规律**：按天的序列存在明显的工作日 / 周末差异时，用“最近 4 周同一星期几的均值”预测对应日期。
                    - 累计类问题（月底能到多少）= 已发生的累计值 + 剩余天数 × 日均预测值。
                    - 不要使用现有数据支撑不了的复杂模型，也不要编造外部因素。

                    ## 如何解读
                    - 给出区间而不是单点：根据近期序列的波动给出乐观 / 中性 / 保守三档。
                    - 历史点太少（不足 14 个）或波动很大时，明确说明预测不可靠。
                    - 大促、节假日、政策变化会让历史规律失效，要提醒用户。

                    ## 输出要求
                    - 图表用折线图：历史值一条序列，预测值单独一条序列（名称里带“预测”）。
                    - 结论一句话：“按近 N 天趋势，预计未来 M 天日均约 X，合计约 Y（区间 A~B）”。
                    - 写清所用方法、历史窗口和前提假设，并给出 1~2 条让预测更准的建议（补充更长历史、剔除异常日等）。
                    """));
}
