package com.get.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.get.auth.Perm;
import com.get.common.Json;
import com.get.entity.SpaceRole;
import com.get.mapper.CoreMappers.SpaceRoleMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** 启动时初始化系统角色和 data 目录，并给已有的库补上后来新增的列 */
@Slf4j
@Component
@Order(1)
@RequiredArgsConstructor
public class DataSeeder implements ApplicationRunner {
    private final SpaceRoleMapper roleMapper;
    private final AppProperties props;
    private final JdbcTemplate jdbc;

    @Override
    public void run(ApplicationArguments args) throws Exception {
        // schema.sql 只会建不存在的表；已有表上新增的列在这里补（MySQL 没有 ADD COLUMN IF NOT EXISTS）
        addColumn("chat_turn", "asker", "VARCHAR(160) NULL COMMENT '提问人：u:用户 id；通道里提问为 通道类型:发送人（统计指标被多少人问到用）' AFTER user_id");
        // 低频指标自动清理：最近使用 / 维护时间、长期保留、待清理日期
        addColumn("metric_def", "last_used_at", "DATETIME(3) NULL COMMENT '最近一次被使用：真人问数命中（不含评测 / RSI）、试跑口径、定时任务取数' AFTER use_count");
        addColumn("metric_def", "last_maintained_at", "DATETIME(3) NULL COMMENT '最近一次有人维护：修改指标，或在低频清理里点「还要用」' AFTER last_used_at");
        addColumn("metric_def", "keep_forever", "TINYINT(1) NOT NULL DEFAULT 0 COMMENT '长期保留：不参与低频清理' AFTER last_maintained_at");
        addColumn("metric_def", "cleanup_at", "DATE NULL COMMENT '低频清理：被标记为待清理后，到这一天移进回收站' AFTER keep_forever");
        // 指标白名单（keep_forever 就是白名单标记，原来叫「长期保留」）：原因、谁加的、什么时候加的
        addColumn("metric_def", "whitelist_reason", "VARCHAR(200) NULL COMMENT '加入白名单的原因' AFTER keep_forever");
        addColumn("metric_def", "whitelisted_by", "BIGINT NULL COMMENT '谁加入的白名单' AFTER whitelist_reason");
        addColumn("metric_def", "whitelisted_at", "DATETIME(3) NULL COMMENT '加入白名单的时间' AFTER whitelisted_by");
        // 问答页上在回复内容上划词打标
        addColumn("eval_annotation", "marks", "JSON NULL COMMENT '回复内容上的片段标注（划词打标）' AFTER corrected_sql");
        // 报表一键美化：方案与美化前的版式
        addColumn("report", "style", "JSON NULL COMMENT '报表样式（一键美化）：方案、美化时间、美化前的版式' AFTER status");
        // RSI 每日定时：区分手动和定时发起的运行
        addColumn("rsi_run", "trigger_type", "VARCHAR(16) NOT NULL DEFAULT 'manual' COMMENT 'manual 手动 / schedule 每日定时' AFTER name");
        // 指标血缘：派生 / 复合指标依赖的上游指标
        addColumn("metric_def", "depends_on", "JSON NULL COMMENT '依赖的指标 id：派生指标→所基于的原子指标（0~1 个）；复合指标→参与计算的派生指标（至少 1 个）' AFTER source_tables");
        // 报表广场文件夹：报表放在哪个文件夹里
        addColumn("report", "folder_id", "BIGINT NULL COMMENT '所在文件夹（report_folder.id）；NULL = 不在文件夹里，直接在报表广场首页' AFTER style");
        // 报表 Tab 页、层级目录等报表级设置
        addColumn("report", "config", "JSON NULL COMMENT '报表设置：Tab 页（每页的筛选）、Tab 样式、层级目录' AFTER folder_id");
        // 报表打开记录：低频报表推送用（多久没人打开、累计打开次数）。加列时把已有报表的「最近打开」记成现在：
        // 以前没有记录，从上线这天开始算，免得老报表一上线就全被当成没人看
        boolean viewTracking = addColumn("report", "last_viewed_at", "DATETIME(3) NULL COMMENT '最近一次被打开：看报表页、对外 AI 读取、推送；上线前的报表记为上线时间' AFTER config");
        addColumn("report", "last_viewed_by", "BIGINT NULL COMMENT '最近一次打开的人（同一人 30 分钟内重复打开只算一次）' AFTER last_viewed_at");
        addColumn("report", "view_count", "INT NOT NULL DEFAULT 0 COMMENT '累计打开次数（从上线打开记录这天开始统计）' AFTER last_viewed_by");
        if (viewTracking) jdbc.update("UPDATE report SET last_viewed_at = NOW(3), updated_at = updated_at WHERE last_viewed_at IS NULL");
        // 系统角色可以在空间里改 / 删：系统角色全平台共用一份，空间里留一行同标识的覆盖记录，删掉的标记为隐藏
        addColumn("space_role", "hidden", "TINYINT(1) NOT NULL DEFAULT 0 COMMENT '空间里删掉的系统角色：只在这个空间不显示、不能再分配，可以恢复' AFTER is_system");
        // 按回合找参与过的 Agent（人工打标按 Agent 搜索、抽样，评测任务的 Agent）
        addIndex("agent_run", "idx_turn", "(turn_id)");
        // 记忆库文件夹：条目放在哪个文件夹里（0 = 库的根目录）
        addColumn("memory_doc", "folder_id", "BIGINT NOT NULL DEFAULT 0 COMMENT '所在文件夹（memory_folder.id）；0 = 库的根目录' AFTER path");
        addIndex("memory_doc", "idx_store_folder", "(store_id, folder_id)");

        seedRole("owner", "所有者", "空间所有者，拥有全部权限", Perm.ownerPerms());
        seedRole("admin", "管理员", "管理空间资源、数据源、Harness 与成员", Perm.adminPerms());
        seedRole("member", "成员", "可问数，维护指标、记忆库、Skill，做评测与打标", Perm.memberPerms());
        seedRole("guest", "访客", "只读 + 问数；不能导出明细，敏感字段脱敏", Perm.guestPerms());

        for (String d : List.of("skills", "files", "memory", "models", "milvus")) {
            Files.createDirectories(props.dataRoot().resolve(d));
        }
        log.info("GET data dir: {}", props.dataRoot());
    }

    /** 列不存在时加上；返回这次是否新加了列 */
    private boolean addColumn(String table, String column, String definition) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                Integer.class, table, column);
        if (n != null && n > 0) return false;
        jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        log.info("schema upgrade: added column {}.{}", table, column);
        return true;
    }

    /** 索引不存在时加上 */
    private void addIndex(String table, String index, String columns) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ?",
                Integer.class, table, index);
        if (n != null && n > 0) return;
        jdbc.execute("ALTER TABLE " + table + " ADD INDEX " + index + " " + columns);
        log.info("schema upgrade: added index {}.{}", table, index);
    }

    private void seedRole(String code, String name, String desc, Set<String> perms) {
        SpaceRole r = roleMapper.selectOne(new LambdaQueryWrapper<SpaceRole>().isNull(SpaceRole::getSpaceId).eq(SpaceRole::getCode, code));
        var arr = Json.arr();
        new TreeSet<>(perms).forEach(arr::add);
        if (r == null) {
            r = new SpaceRole();
            r.setCode(code);
            r.setName(name);
            r.setDescription(desc);
            r.setPermissions(arr);
            r.setIsSystem(true);
            roleMapper.insert(r);
        } else {
            // 系统角色权限随版本更新
            r.setName(name);
            r.setDescription(desc);
            r.setPermissions(arr);
            roleMapper.updateById(r);
        }
    }
}
