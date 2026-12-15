package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.ApiTokenService;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.R;
import com.get.config.AppProperties;
import com.get.entity.OpenEntities.ApiToken;
import com.get.mapper.OpenMappers.ApiTokenMapper;
import com.get.service.OpenMcpService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 访问令牌：给外部 AI 调用 GET 的 MCP 服务用。每个人管理自己在当前空间里的令牌；
 * 令牌的权限就是这个人在该空间的角色权限。这些接口只接受登录态，令牌自己不能再签发令牌。
 */
@RestController
@RequestMapping("/api/access-tokens")
@RequiredArgsConstructor
public class AccessTokenController {
    private static final int MAX_PER_USER = 20;

    private final ApiTokenMapper mapper;
    private final ApiTokenService tokenService;
    private final OpenMcpService mcp;
    private final AppProperties props;

    @GetMapping
    public R<List<ApiToken>> list() {
        return R.ok(mapper.selectList(mine().orderByDesc(ApiToken::getId)));
    }

    public record CreateReq(String name, Integer days) {}

    /** 新建令牌。返回里的 token 是明文，只有这一次能看到 */
    @PostMapping
    public R<ObjectNode> create(@RequestBody CreateReq req) {
        String name = req.name() == null ? "" : req.name().trim();
        BizException.check(!name.isEmpty() && name.length() <= 64, "请给令牌起个名字（64 字以内），方便以后辨认是给谁用的");
        BizException.check(req.days() == null || (req.days() >= 0 && req.days() <= 3650), "有效天数应在 1~3650 之间，0 或不填表示长期有效");
        BizException.check(mapper.selectCount(mine()) < MAX_PER_USER, "每个人在一个空间里最多保留 " + MAX_PER_USER + " 个令牌，请先吊销不用的");
        ApiTokenService.Issued issued = tokenService.issue(UserContext.spaceId(), UserContext.userId(), name, req.days());
        ObjectNode out = (ObjectNode) Json.tree(issued.token());
        out.put("token", issued.plain());
        return R.ok(out);
    }

    @DeleteMapping("/{id}")
    public R<Void> revoke(@PathVariable Long id) {
        ApiToken t = mapper.selectOne(mine().eq(ApiToken::getId, id));
        if (t == null) throw BizException.notFound("访问令牌");
        ApiToken u = new ApiToken();
        u.setId(t.getId());
        u.setRevoked(true);
        mapper.updateById(u);
        return R.ok();
    }

    /** MCP 服务的接入信息：地址、协议版本、当前账号能用的工具 */
    @GetMapping("/mcp")
    public R<ObjectNode> mcpInfo() {
        UserContext.spaceId();
        ObjectNode out = Json.obj();
        out.put("url", props.getPublicUrl().replaceAll("/+$", "") + "/mcp");
        ArrayNode versions = Json.arr();
        OpenMcpController.VERSIONS.forEach(versions::add);
        out.set("protocolVersions", versions);
        out.set("tools", mcp.listTools());
        return R.ok(out);
    }

    private LambdaQueryWrapper<ApiToken> mine() {
        return new LambdaQueryWrapper<ApiToken>().eq(ApiToken::getSpaceId, UserContext.spaceId())
                .eq(ApiToken::getUserId, UserContext.userId()).eq(ApiToken::getRevoked, false);
    }
}
