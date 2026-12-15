package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.AuthInterceptor;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.R;
import com.get.entity.Space;
import com.get.entity.SpaceMember;
import com.get.entity.SpaceRole;
import com.get.entity.User;
import com.get.mapper.CoreMappers.SpaceMapper;
import com.get.mapper.CoreMappers.SpaceMemberMapper;
import com.get.mapper.CoreMappers.SpaceRoleMapper;
import com.get.mapper.CoreMappers.UserMapper;
import com.get.service.ExecutorClient;
import com.get.service.JdbcService;
import com.get.service.MetricMvService;
import com.get.service.SpaceService;
import com.get.service.Storage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** 空间：我的空间列表、当前空间信息、成员管理、角色（权限点组合）管理 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class SpaceController {
    private static final Pattern ROLE_CODE = Pattern.compile("^[a-z][a-z0-9_-]{1,31}$");


    private final SpaceMapper spaceMapper;
    private final SpaceMemberMapper memberMapper;
    private final SpaceRoleMapper roleMapper;
    private final AuthInterceptor authInterceptor;
    private final UserMapper userMapper;
    private final SpaceService spaceService;
    private final ExecutorClient executor;
    private final Storage storage;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final MetricMvService mvService;
    private final JdbcService jdbcService;

    // ------------------------------------------------------------------ 空间

    @GetMapping("/api/spaces")
    public R<List<ObjectNode>> mySpaces() {
        List<SpaceMember> ms = memberMapper.selectList(new LambdaQueryWrapper<SpaceMember>()
                .eq(SpaceMember::getUserId, UserContext.userId()).orderByAsc(SpaceMember::getJoinedAt));
        List<ObjectNode> out = new ArrayList<>();
        for (SpaceMember m : ms) {
            Space s = spaceMapper.selectById(m.getSpaceId());
            if (s == null) continue;
            ObjectNode o = Json.obj();
            o.put("id", s.getId());
            o.put("name", s.getName());
            o.put("description", s.getDescription());
            o.put("type", s.getType());
            o.put("ownerId", s.getOwnerId());
            o.put("roleCode", m.getRoleCode());
            o.put("memberCount", memberCount(s.getId()));
            out.add(o);
        }
        return R.ok(out);
    }

    @PostMapping("/api/spaces")
    public R<Space> create(@RequestBody JsonNode body) {
        String name = text(body, "name");
        BizException.check(name != null && !name.isBlank(), "空间名称不能为空");
        BizException.check(name.length() <= 64, "空间名称最长 64 个字符");
        String desc = text(body, "description");
        BizException.check(desc == null || desc.length() <= 512, "描述最长 512 个字符");
        return R.ok(spaceService.createSpace(UserContext.userId(), name, desc, "team"));
    }

    @GetMapping("/api/space")
    public R<ObjectNode> current() {
        Space s = currentSpace();
        UserContext.Ctx c = UserContext.get();
        ObjectNode o = Json.obj();
        o.set("space", Json.tree(s));
        o.set("perms", Json.arr(new TreeSet<>(c.getPerms())));
        o.put("roleCode", c.getRoleCode());
        o.put("isSystemAdmin", c.isAdmin());
        o.put("memberCount", memberCount(s.getId()));
        return R.ok(o);
    }

    @PutMapping("/api/space")
    @RequirePerm(Perm.SPACE_EDIT)
    public R<Space> update(@RequestBody JsonNode body) {
        Space s = currentSpace();
        String name = text(body, "name");
        if (name != null) {
            BizException.check(!name.isBlank(), "空间名称不能为空");
            BizException.check(name.length() <= 64, "空间名称最长 64 个字符");
            s.setName(name);
        }
        if (body.has("description")) {
            String desc = text(body, "description");
            BizException.check(desc == null || desc.length() <= 512, "描述最长 512 个字符");
            s.setDescription(desc == null ? "" : desc);
        }
        spaceMapper.updateById(s);
        return R.ok(spaceMapper.selectById(s.getId()));
    }

    /** 删除空间：连同空间内全部业务数据、向量与文件一并清理（不可恢复） */
    @DeleteMapping("/api/space")
    @RequirePerm(Perm.SPACE_DELETE)
    public R<Void> delete() {
        Space s = currentSpace();
        purge(s.getId());
        return R.ok();
    }

    private void purge(String spaceId) {
        // 要清的表先查好：查不到就什么都不删，免得只删了空间本身、把数据留成没人管的孤儿
        List<String> tables = spaceTables();
        if (!tables.contains("space_member")) throw new BizException(500, "读取库结构失败，空间没有删除，请稍后重试");

        // 0) 指标物化加速建在数据源里的视图：趁数据源配置还在，先尽力删掉
        try {
            mvService.dropAllForSpace(spaceId);
        } catch (Exception e) {
            log.warn("drop materialized views of space {} failed: {}", spaceId, e.getMessage());
        }
        // 1) 先收集需要到执行器清理的对象（向量、通道长连接、CLI 工具的家目录）
        List<String> metricIds = ids("SELECT id FROM metric_def WHERE space_id = ?", spaceId);
        List<String> skillIds = ids("SELECT id FROM skill WHERE space_id = ?", spaceId);
        List<String> pluginIds = ids("SELECT id FROM tool_plugin WHERE space_id = ?", spaceId);
        List<String> storeIds = ids("SELECT id FROM memory_store WHERE space_id = ?", spaceId);
        List<String> channelIds = ids("SELECT id FROM message_channel WHERE space_id = ?", spaceId);
        List<String> cliIds = ids("SELECT id FROM cli_tool WHERE space_id = ?", spaceId);

        // 2) 数据库：子表（无 space_id）→ 带 space_id 的表 → 空间本身
        tx.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM model_def WHERE provider_id IN (SELECT id FROM model_provider WHERE space_id = ?)", spaceId);
            jdbc.update("DELETE FROM skill_version WHERE skill_id IN (SELECT id FROM skill WHERE space_id = ?)", spaceId);
            jdbc.update("DELETE FROM tool_item WHERE plugin_id IN (SELECT id FROM tool_plugin WHERE space_id = ?)", spaceId);
            jdbc.update("DELETE FROM session_event WHERE session_id IN (SELECT id FROM chat_session WHERE space_id = ?)", spaceId);
            jdbc.update("DELETE FROM memory_revision WHERE store_id IN (SELECT id FROM memory_store WHERE space_id = ?)", spaceId);
            jdbc.update("DELETE FROM rsi_iteration WHERE rsi_run_id IN (SELECT id FROM rsi_run WHERE space_id = ?)", spaceId);
            for (String t : tables) jdbc.update("DELETE FROM `" + t + "` WHERE space_id = ?", spaceId);
            jdbc.update("DELETE FROM space WHERE id = ?", spaceId);
        });

        // JDBC 数据源的连接池：数据源已经删了，空闲连接立刻关掉，不等 5 分钟后的回收
        for (String id : pluginIds) {
            try {
                jdbcService.evict(Long.valueOf(id));
            } catch (Exception e) {
                log.debug("evict jdbc pool {} failed: {}", id, e.getMessage());
            }
        }
        // 3) 执行器侧尽力清理（失败不影响删除结果）
        if (executor.healthy()) {
            for (String id : channelIds) quiet("/channels/stop", Json.obj().put("channel_id", id));
            for (String id : metricIds) quiet("/embed/delete", embedDel(spaceId, "metric", "metric", id));
            for (String id : skillIds) quiet("/embed/delete", embedDel(spaceId, "skill", "skill", id));
            for (String id : pluginIds) quiet("/embed/delete", embedDel(spaceId, "table", id, null));
            for (String id : storeIds) quiet("/embed/delete", embedDel(spaceId, "memory", id, null));
            for (String id : cliIds) quiet("/cli/forget", cliForget(spaceId, id));
        }

        // 4) data 目录下该空间的文件（cli 下是 CLI 工具的家目录，lark-cli 在里面存着应用凭据）
        for (String dir : List.of("files", "memory", "skills", "cli")) {
            Storage.deleteRecursively(storage.root().resolve(dir).resolve(Storage.safe(spaceId)));
        }
        log.info("space {} deleted by user {}", spaceId, UserContext.userId());
    }

    /**
     * 删除空间时按空间清理的表：库里所有带 space_id 列的表（空间表本身除外）。
     * 从库结构里现查、不手写清单，新加的表自动纳入，不会漏删。没有 space_id 的子表在 purge 里按父表单独清。
     */
    private List<String> spaceTables() {
        return jdbc.queryForList("SELECT c.TABLE_NAME FROM information_schema.COLUMNS c JOIN information_schema.TABLES t"
                + " ON t.TABLE_SCHEMA = c.TABLE_SCHEMA AND t.TABLE_NAME = c.TABLE_NAME"
                + " WHERE c.TABLE_SCHEMA = DATABASE() AND c.COLUMN_NAME = 'space_id' AND t.TABLE_TYPE = 'BASE TABLE'"
                + " AND c.TABLE_NAME <> 'space' ORDER BY c.TABLE_NAME", String.class);
    }

    private List<String> ids(String sql, String spaceId) {
        return jdbc.queryForList(sql, String.class, spaceId);
    }

    private static ObjectNode cliForget(String spaceId, String toolId) {
        ObjectNode b = Json.obj();
        b.set("tool", Json.obj().put("id", toolId).put("space_id", spaceId));
        return b;
    }

    private static ObjectNode embedDel(String spaceId, String kind, String storeId, String refId) {
        ObjectNode b = Json.obj().put("space_id", spaceId).put("kind", kind).put("store_id", storeId);
        if (refId != null) b.put("ref_id", refId);
        return b;
    }

    private void quiet(String path, ObjectNode body) {
        try {
            executor.post(path, body, 15);
        } catch (Exception e) {
            log.debug("cleanup {} failed: {}", path, e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 成员

    @GetMapping("/api/space/members")
    public R<List<ObjectNode>> members() {
        String spaceId = UserContext.spaceId();
        List<SpaceMember> ms = memberMapper.selectList(new LambdaQueryWrapper<SpaceMember>()
                .eq(SpaceMember::getSpaceId, spaceId).orderByAsc(SpaceMember::getJoinedAt));
        Map<Long, User> users = new HashMap<>();
        if (!ms.isEmpty()) {
            for (User u : userMapper.selectBatchIds(ms.stream().map(SpaceMember::getUserId).toList())) users.put(u.getId(), u);
        }
        List<ObjectNode> out = new ArrayList<>();
        for (SpaceMember m : ms) out.add(memberView(m, users.get(m.getUserId())));
        return R.ok(out);
    }

    @PostMapping("/api/space/members")
    @RequirePerm(Perm.MEMBER_MANAGE)
    public R<ObjectNode> addMember(@RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        BizException.check(body.hasNonNull("userId"), "请选择要添加的用户");
        long userId = body.get("userId").asLong();
        String roleCode = text(body, "roleCode");
        if (roleCode == null || roleCode.isBlank()) roleCode = "member";
        User u = userMapper.selectById(userId);
        if (u == null || !"active".equals(u.getStatus())) throw BizException.notFound("用户");
        requireRole(spaceId, roleCode);
        requireOwnerFor(roleCode);
        BizException.check(spaceService.member(spaceId, userId) == null, "该用户已是空间成员");
        SpaceMember m = new SpaceMember();
        m.setSpaceId(spaceId);
        m.setUserId(userId);
        m.setRoleCode(roleCode);
        JsonNode attrs = body.get("attrs");
        if (attrs != null && !attrs.isNull()) {
            BizException.check(attrs.isObject(), "attrs 必须是 JSON 对象");
            m.setAttrs(attrs);
        }
        memberMapper.insert(m);
        return R.ok(memberView(memberMapper.selectById(m.getId()), u));
    }

    @PutMapping("/api/space/members/{id}")
    @RequirePerm(Perm.MEMBER_MANAGE)
    public R<ObjectNode> updateMember(@PathVariable Long id, @RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        SpaceMember m = member(spaceId, id);
        String roleCode = text(body, "roleCode");
        if (roleCode != null && !roleCode.isBlank() && !roleCode.equals(m.getRoleCode())) {
            requireRole(spaceId, roleCode);
            requireOwnerFor(roleCode);
            if ("owner".equals(m.getRoleCode())) {
                requireOwnerFor("owner");
                BizException.check(ownerCount(spaceId) > 1, "空间至少需要保留一位所有者，请先把所有者转交给其他成员");
            }
            m.setRoleCode(roleCode);
        }
        JsonNode attrs = body.get("attrs");
        if (attrs != null) {
            BizException.check(attrs.isNull() || attrs.isObject(), "attrs 必须是 JSON 对象");
            m.setAttrs(attrs.isNull() ? Json.obj() : attrs);
        }
        memberMapper.updateById(m);
        return R.ok(memberView(memberMapper.selectById(m.getId()), userMapper.selectById(m.getUserId())));
    }

    /** 移除成员；成员也可以移除自己（退出空间），无需成员管理权限 */
    @DeleteMapping("/api/space/members/{id}")
    public R<Void> removeMember(@PathVariable Long id) {
        String spaceId = UserContext.spaceId();
        SpaceMember m = member(spaceId, id);
        boolean self = m.getUserId().equals(UserContext.userId());
        if (!self) UserContext.require(Perm.MEMBER_MANAGE);
        if ("owner".equals(m.getRoleCode())) {
            if (!self) requireOwnerFor("owner");
            BizException.check(ownerCount(spaceId) > 1, "空间至少需要保留一位所有者，不能移除唯一的所有者");
        }
        memberMapper.deleteById(m.getId());
        return R.ok();
    }

    // ------------------------------------------------------------------ 角色

    /**
     * 当前空间里实际生效的角色：系统角色（owner / admin / member / guest，全平台共用一份）+ 本空间的自定义角色。
     * 系统角色在这个空间里改过时显示改过的那份（customized = true）；在这个空间里删掉的不出现（见 /roles/hidden）。
     */
    @GetMapping("/api/space/roles")
    public R<List<ObjectNode>> roles() {
        String spaceId = UserContext.spaceId();
        List<SpaceRole> all = rolesOf(spaceId);
        Map<String, SpaceRole> own = ownSystemRows(all);
        List<ObjectNode> out = new ArrayList<>();
        for (SpaceRole r : all) {
            if (r.getSpaceId() == null) {
                SpaceRole o = own.get(r.getCode());
                if (o != null && Boolean.TRUE.equals(o.getHidden())) continue;
                ObjectNode n = roleView(spaceId, o != null ? o : r);
                n.put("isSystem", true);
                n.put("customized", o != null);
                out.add(n);
            } else if (!own.containsKey(r.getCode())) {
                out.add(roleView(spaceId, r));
            }
        }
        return R.ok(out);
    }

    /** 在当前空间里删掉的系统角色（可以恢复）：名称、说明是系统默认的 */
    @GetMapping("/api/space/roles/hidden")
    public R<List<ObjectNode>> hiddenRoles() {
        List<SpaceRole> all = rolesOf(UserContext.spaceId());
        Map<String, SpaceRole> own = ownSystemRows(all);
        List<ObjectNode> out = new ArrayList<>();
        for (SpaceRole r : all) {
            SpaceRole o = r.getSpaceId() == null ? own.get(r.getCode()) : null;
            if (o == null || !Boolean.TRUE.equals(o.getHidden())) continue;
            out.add(Json.obj().put("code", r.getCode()).put("name", r.getName())
                    .put("description", r.getDescription() == null ? "" : r.getDescription()));
        }
        return R.ok(out);
    }

    @PostMapping("/api/space/roles")
    @RequirePerm(Perm.MEMBER_MANAGE)
    public R<SpaceRole> createRole(@RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        String code = text(body, "code");
        String name = text(body, "name");
        BizException.check(code != null && ROLE_CODE.matcher(code).matches(), "角色标识须以小写字母开头，只能包含小写字母、数字、下划线、横线（2-32 位）");
        BizException.check(name != null && !name.isBlank() && name.length() <= 64, "角色名称不能为空且最长 64 个字符");
        BizException.check(roleMapper.selectCount(new LambdaQueryWrapper<SpaceRole>()
                .eq(SpaceRole::getCode, code)
                .and(w -> w.isNull(SpaceRole::getSpaceId).or().eq(SpaceRole::getSpaceId, spaceId))) == 0, "角色标识已存在（不能与系统角色重名）");
        SpaceRole r = new SpaceRole();
        r.setSpaceId(spaceId);
        r.setCode(code);
        r.setName(name);
        r.setDescription(limit(text(body, "description"), 256));
        r.setPermissions(perms(body.get("permissions"), Set.of()));
        r.setIsSystem(false);
        r.setHidden(false);
        roleMapper.insert(r);
        return R.ok(roleMapper.selectById(r.getId()));
    }

    /**
     * 修改角色。自定义角色直接改；系统角色第一次在这个空间里改时，复制一份成为本空间的覆盖记录（其他空间不受影响），
     * 之后改的都是这一份。所有者角色只能由所有者改，而且只能改名称和说明（始终拥有全部权限）。
     */
    @PutMapping("/api/space/roles/{id}")
    @RequirePerm(Perm.MEMBER_MANAGE)
    public R<SpaceRole> updateRole(@PathVariable Long id, @RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        SpaceRole r = editableRole(spaceId, id);
        boolean owner = "owner".equals(r.getCode());
        if (owner) requireOwnerFor("owner");
        if (r.getSpaceId() == null) r = overrideOf(spaceId, r, false);
        String name = text(body, "name");
        if (name != null) {
            BizException.check(!name.isBlank() && name.length() <= 64, "角色名称不能为空且最长 64 个字符");
            r.setName(name.trim());
        }
        if (body.has("description")) {
            String d = limit(text(body, "description"), 256);
            r.setDescription(d == null ? "" : d);
        }
        if (body.has("permissions") && !owner) {
            ArrayNode p = perms(body.get("permissions"), permSet(r.getPermissions()));
            BizException.check(p.size() > 0, "至少保留一个权限点");
            BizException.check(!locksSelfOut(r.getCode(), permSet(p)),
                    "这是你自己当前的角色，去掉「成员管理」权限后你就不能再管理成员和角色了；如需这样改，请让空间所有者操作");
            r.setPermissions(p);
        }
        if (r.getId() == null) roleMapper.insert(r);
        else roleMapper.updateById(r);
        return R.ok(roleMapper.selectById(r.getId()));
    }

    /**
     * 删除角色：还有成员在用时不能删。自定义角色直接删；系统角色全平台共用，只在这个空间里标记为删除
     * （留一行覆盖记录，其他空间不受影响，可以恢复）。所有者角色不能删。
     */
    @DeleteMapping("/api/space/roles/{id}")
    @RequirePerm(Perm.MEMBER_MANAGE)
    public R<Void> deleteRole(@PathVariable Long id) {
        String spaceId = UserContext.spaceId();
        SpaceRole r = editableRole(spaceId, id);
        BizException.check(!"owner".equals(r.getCode()), "所有者角色不能删除：空间至少要有一位所有者");
        BizException.check(memberMapper.selectCount(new LambdaQueryWrapper<SpaceMember>()
                .eq(SpaceMember::getSpaceId, spaceId).eq(SpaceMember::getRoleCode, r.getCode())) == 0, "仍有成员使用该角色，请先调整这些成员的角色");
        if (r.getSpaceId() == null) {
            roleMapper.insert(overrideOf(spaceId, r, true));
        } else if (isSystemCode(r.getCode())) {
            r.setHidden(true);
            roleMapper.updateById(r);
        } else {
            roleMapper.deleteById(r.getId());
        }
        return R.ok();
    }

    /** 系统角色恢复默认：去掉这个空间里的覆盖记录（改过的回到系统默认，删掉的重新出现） */
    @PostMapping("/api/space/roles/reset")
    @RequirePerm(Perm.MEMBER_MANAGE)
    public R<Void> resetRole(@RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        String code = text(body, "code");
        BizException.check(code != null && isSystemCode(code), "只有系统内置角色可以恢复默认");
        if ("owner".equals(code)) requireOwnerFor("owner");
        SpaceRole own = ownRow(spaceId, code);
        if (own == null) return R.ok();
        SpaceRole sys = roleMapper.selectOne(new LambdaQueryWrapper<SpaceRole>()
                .isNull(SpaceRole::getSpaceId).eq(SpaceRole::getCode, code).last("limit 1"));
        BizException.check(Boolean.TRUE.equals(own.getHidden()) || !locksSelfOut(code, permSet(sys.getPermissions())),
                "这是你自己当前的角色，恢复默认后你就不能再管理成员和角色了；如需这样改，请让空间所有者操作");
        roleMapper.deleteById(own.getId());
        return R.ok();
    }

    /** 全部权限点（角色编辑器按 group 分组展示） */
    @GetMapping("/api/space/perms")
    public R<List<ObjectNode>> allPerms() {
        List<ObjectNode> out = new ArrayList<>();
        Perm.ALL.forEach((key, v) -> out.add(Json.obj().put("key", key).put("group", v[0]).put("label", v[1])));
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 辅助

    private Space currentSpace() {
        Space s = spaceMapper.selectById(UserContext.spaceId());
        if (s == null) throw BizException.notFound("空间");
        return s;
    }

    private long memberCount(String spaceId) {
        return memberMapper.selectCount(new LambdaQueryWrapper<SpaceMember>().eq(SpaceMember::getSpaceId, spaceId));
    }

    private long ownerCount(String spaceId) {
        return memberMapper.selectCount(new LambdaQueryWrapper<SpaceMember>()
                .eq(SpaceMember::getSpaceId, spaceId).eq(SpaceMember::getRoleCode, "owner"));
    }

    private SpaceMember member(String spaceId, Long id) {
        SpaceMember m = id == null ? null : memberMapper.selectById(id);
        if (m == null || !m.getSpaceId().equals(spaceId)) throw BizException.notFound("成员");
        return m;
    }

    /** 角色必须是系统内置角色或当前空间的自定义角色 */
    private void requireRole(String spaceId, String code) {
        BizException.check(authInterceptor.effectiveRole(spaceId, code) != null, "角色不存在或已在本空间删除: " + code);
    }

    /** 授予/变更所有者角色只能由所有者（或平台系统管理员）操作 */
    private void requireOwnerFor(String roleCode) {
        if (!"owner".equals(roleCode)) return;
        UserContext.Ctx c = UserContext.get();
        if (c == null || !("owner".equals(c.getRoleCode()) || c.isAdmin())) throw new BizException(403, "只有空间所有者可以授予或变更所有者角色");
    }

    /**
     * 要改 / 删的角色：本空间的自定义角色，或系统角色。系统角色传全局那一行或本空间覆盖记录的 id 都行：
     * 本空间已有覆盖记录时统一落到那一行；还没有时返回全局行（调用方据此新建覆盖记录，绝不直接改全局行）。
     */
    private SpaceRole editableRole(String spaceId, Long id) {
        SpaceRole r = id == null ? null : roleMapper.selectById(id);
        if (r == null || (r.getSpaceId() != null && !r.getSpaceId().equals(spaceId))) throw BizException.notFound("角色");
        if (r.getSpaceId() == null) {
            SpaceRole own = ownRow(spaceId, r.getCode());
            if (own != null) r = own;
        }
        if (Boolean.TRUE.equals(r.getHidden())) throw new BizException("这个角色已在本空间删除，请先恢复");
        return r;
    }

    /** 系统角色 + 当前空间自己的角色行（自定义角色、系统角色的覆盖记录）：系统角色在前 */
    private List<SpaceRole> rolesOf(String spaceId) {
        return roleMapper.selectList(new LambdaQueryWrapper<SpaceRole>()
                .and(w -> w.isNull(SpaceRole::getSpaceId).or().eq(SpaceRole::getSpaceId, spaceId))
                .orderByDesc(SpaceRole::getIsSystem).orderByAsc(SpaceRole::getId));
    }

    /** 本空间里系统角色的覆盖记录（改过或删过的系统角色），按标识 */
    private static Map<String, SpaceRole> ownSystemRows(List<SpaceRole> all) {
        Set<String> sys = new HashSet<>();
        for (SpaceRole r : all) if (r.getSpaceId() == null) sys.add(r.getCode());
        Map<String, SpaceRole> own = new HashMap<>();
        for (SpaceRole r : all) if (r.getSpaceId() != null && sys.contains(r.getCode())) own.put(r.getCode(), r);
        return own;
    }

    private SpaceRole ownRow(String spaceId, String code) {
        return roleMapper.selectOne(new LambdaQueryWrapper<SpaceRole>()
                .eq(SpaceRole::getSpaceId, spaceId).eq(SpaceRole::getCode, code).last("limit 1"));
    }

    private boolean isSystemCode(String code) {
        return roleMapper.selectCount(new LambdaQueryWrapper<SpaceRole>().isNull(SpaceRole::getSpaceId).eq(SpaceRole::getCode, code)) > 0;
    }

    /** 系统角色在这个空间里的覆盖记录（还没保存）：从系统默认复制名称、说明和权限点 */
    private static SpaceRole overrideOf(String spaceId, SpaceRole sys, boolean hidden) {
        SpaceRole o = new SpaceRole();
        o.setSpaceId(spaceId);
        o.setCode(sys.getCode());
        o.setName(sys.getName());
        o.setDescription(sys.getDescription());
        o.setPermissions(sys.getPermissions());
        o.setIsSystem(true);
        o.setHidden(hidden);
        return o;
    }

    private ObjectNode roleView(String spaceId, SpaceRole r) {
        ObjectNode o = (ObjectNode) Json.tree(r);
        o.remove("hidden");
        // 所有者始终拥有全部权限（含以后新增的权限点），不看存下来的那份
        if ("owner".equals(r.getCode())) o.set("permissions", Json.arr(new TreeSet<>(Perm.ownerPerms())));
        o.put("memberCount", memberMapper.selectCount(new LambdaQueryWrapper<SpaceMember>()
                .eq(SpaceMember::getSpaceId, spaceId).eq(SpaceMember::getRoleCode, r.getCode())));
        return o;
    }

    /** 改完之后操作者自己会不会失去成员管理权限（改的是自己当前的角色；平台系统管理员不受限） */
    private static boolean locksSelfOut(String roleCode, Set<String> newPerms) {
        UserContext.Ctx c = UserContext.get();
        return c != null && !c.isAdmin() && roleCode.equals(c.getRoleCode()) && !newPerms.contains(Perm.MEMBER_MANAGE);
    }

    private static Set<String> permSet(JsonNode arr) {
        Set<String> s = new HashSet<>();
        if (arr != null && arr.isArray()) arr.forEach(x -> s.add(x.asText()));
        return s;
    }

    /** 校验权限点：必须是已定义的权限点；新加的不能超出操作者自身拥有的权限（防止越权授予），角色原来就有的可以保留 */
    private ArrayNode perms(JsonNode n, Set<String> had) {
        BizException.check(n != null && n.isArray(), "permissions 必须是权限点数组");
        Set<String> out = new TreeSet<>();
        for (JsonNode p : n) {
            String key = p.asText();
            BizException.check(Perm.ALL.containsKey(key), "未知的权限点: " + key);
            BizException.check(UserContext.has(key) || had.contains(key), "不能授予自己没有的权限: " + key);
            out.add(key);
        }
        return Json.arr(out);
    }

    private ObjectNode memberView(SpaceMember m, User u) {
        ObjectNode o = (ObjectNode) Json.tree(m);
        if (m.getAttrs() == null) o.set("attrs", Json.obj());
        if (u != null) {
            o.put("username", u.getUsername());
            o.put("displayName", u.getDisplayName());
            o.put("email", u.getEmail());
            o.put("avatar", u.getAvatar());
            o.put("status", u.getStatus());
        }
        return o;
    }

    private static String text(JsonNode body, String field) {
        JsonNode v = body == null ? null : body.get(field);
        return v == null || v.isNull() ? null : v.asText().trim();
    }

    private static String limit(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
