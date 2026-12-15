package com.get.auth;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.get.common.BizException;
import com.get.config.AppProperties;
import com.get.entity.OpenEntities.ApiToken;
import com.get.entity.SpaceMember;
import com.get.entity.SpaceRole;
import com.get.entity.User;
import com.get.mapper.CoreMappers.SpaceMemberMapper;
import com.get.mapper.CoreMappers.SpaceRoleMapper;
import com.get.mapper.CoreMappers.UserMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.HashSet;
import java.util.Set;

/**
 * 鉴权 + 空间隔离：
 * 1. 校验 Authorization: Bearer token（SSE / 下载等无法带头的场景可用 ?token=）
 * 2. 解析 X-Space-Id（或 ?spaceId=），校验当前用户是该空间成员，加载角色权限
 * 3. 校验 @RequirePerm
 * 内部接口 /api/internal/** 使用 X-Internal-Token 校验，供执行器回调。
 * 访问令牌（get_pat_…）只能用于对外的 /api/open/**（GET 的 MCP 服务），身份和空间都以令牌登记的为准。
 */
@Component
@RequiredArgsConstructor
public class AuthInterceptor implements HandlerInterceptor {
    private final TokenService tokenService;
    private final ApiTokenService apiTokenService;
    private final UserMapper userMapper;
    private final SpaceMemberMapper memberMapper;
    private final SpaceRoleMapper roleMapper;
    private final AppProperties props;

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse resp, Object handler) {
        if ("OPTIONS".equalsIgnoreCase(req.getMethod())) return true;
        // 以 Spring 实际匹配到的路由模式判断（而非原始 URI），避免 /api/internal;x/... 之类的路径绕过内部鉴权
        Object best = req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String path = best != null ? best.toString() : req.getRequestURI();
        if (req.getRequestURI().contains(";")) throw new BizException(400, "非法请求路径");
        if (path.startsWith("/api/internal/")) {
            String given = req.getHeader("X-Internal-Token");
            if (given == null || !java.security.MessageDigest.isEqual(props.getInternalToken().getBytes(), given.getBytes())) {
                throw BizException.forbidden();
            }
            UserContext.set(new UserContext.Ctx(0L, "system", "system", true, req.getHeader("X-Space-Id"), "owner", Perm.ownerPerms()));
            return true;
        }

        String token = null;
        String auth = req.getHeader("Authorization");
        if (auth != null && auth.startsWith("Bearer ")) token = auth.substring(7);
        if (token == null) token = req.getParameter("token");
        long userId;
        String tokenSpace = null;
        if (token != null && token.startsWith(ApiTokenService.PREFIX)) {
            if (!path.startsWith("/api/open/")) throw new BizException(403, "访问令牌只能用于 GET 的 MCP 服务，不能当登录态使用");
            ApiToken at = apiTokenService.verify(token);
            userId = at.getUserId();
            tokenSpace = at.getSpaceId();
        } else {
            userId = tokenService.verify(token);
        }
        User user = userMapper.selectById(userId);
        if (user == null || !"active".equals(user.getStatus())) throw new BizException(401, "账号不存在或已停用");

        UserContext.Ctx ctx = new UserContext.Ctx(user.getId(), user.getUsername(), user.getDisplayName(),
                Boolean.TRUE.equals(user.getIsAdmin()), null, null, Set.of());

        String spaceId = req.getHeader("X-Space-Id");
        if (spaceId == null || spaceId.isBlank()) spaceId = req.getParameter("spaceId");
        // 账号级接口（我的信息、空间列表、新建空间）不依赖当前空间：忽略可能已失效的空间头
        boolean spaceless = path.startsWith("/api/auth/") || path.equals("/api/spaces");
        if (spaceless) spaceId = null;
        if (tokenSpace != null) spaceId = tokenSpace;
        if (spaceId != null && !spaceId.isBlank()) {
            SpaceMember m = memberMapper.selectOne(new LambdaQueryWrapper<SpaceMember>()
                    .eq(SpaceMember::getSpaceId, spaceId).eq(SpaceMember::getUserId, userId));
            if (m == null) throw new BizException(403, "你不是该空间成员");
            ctx.setSpaceId(spaceId);
            ctx.setRoleCode(m.getRoleCode());
            ctx.setPerms(loadPerms(spaceId, m.getRoleCode()));
        }
        UserContext.set(ctx);

        if (handler instanceof HandlerMethod hm) {
            RequirePerm rp = hm.getMethodAnnotation(RequirePerm.class);
            if (rp == null) rp = hm.getBeanType().getAnnotation(RequirePerm.class);
            if (rp != null) {
                if (ctx.getSpaceId() == null) throw new BizException(400, "请先选择空间");
                boolean ok = false;
                for (String p : rp.value()) ok |= ctx.getPerms().contains(p);
                if (!ok) throw BizException.forbidden();
            }
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest req, HttpServletResponse resp, Object handler, Exception ex) {
        UserContext.clear();
    }

    /**
     * 空间里实际生效的角色：空间自己的那一行（自定义角色，或在这个空间里改过的系统角色）优先，其次系统内置角色；
     * 在这个空间里删掉的系统角色返回 null。
     */
    public SpaceRole effectiveRole(String spaceId, String roleCode) {
        if (roleCode == null || roleCode.isBlank()) return null;
        SpaceRole sys = null;
        for (SpaceRole r : roleMapper.selectList(new LambdaQueryWrapper<SpaceRole>()
                .eq(SpaceRole::getCode, roleCode)
                .and(w -> w.eq(SpaceRole::getSpaceId, spaceId).or().isNull(SpaceRole::getSpaceId)))) {
            if (r.getSpaceId() != null) return Boolean.TRUE.equals(r.getHidden()) ? null : r;
            sys = r;
        }
        return sys;
    }

    /** 角色权限：按空间里实际生效的角色算；所有者始终拥有全部权限（含以后新增的权限点） */
    public Set<String> loadPerms(String spaceId, String roleCode) {
        if ("owner".equals(roleCode)) return new HashSet<>(Perm.ownerPerms());
        return permsOf(effectiveRole(spaceId, roleCode));
    }

    /** 消息通道等没有登录用户的入口按访客处理：用这个空间里的访客角色（可能改过）；访客角色在空间里删掉了，就用系统默认的访客权限 */
    public Set<String> guestPerms(String spaceId) {
        SpaceRole r = effectiveRole(spaceId, "guest");
        return r == null ? new HashSet<>(Perm.guestPerms()) : permsOf(r);
    }

    private static Set<String> permsOf(SpaceRole role) {
        Set<String> perms = new HashSet<>();
        if (role != null && role.getPermissions() != null) role.getPermissions().forEach(n -> perms.add(n.asText()));
        return perms;
    }
}
