package com.get.auth;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.get.common.BizException;
import com.get.common.Crypto;
import com.get.entity.OpenEntities.ApiToken;
import com.get.mapper.OpenMappers.ApiTokenMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;

/**
 * 访问令牌（get_pat_…）：外部 AI 通过 GET 的 MCP 服务调用平台时用它表明身份。
 * 令牌绑定「创建它的人 + 创建时所在的空间」，权限就是这个人在该空间里的角色权限；
 * 库里只存 SHA-256，明文只在创建时返回一次；只能用于 /api/open/**，不能当登录态用。
 */
@Service
@RequiredArgsConstructor
public class ApiTokenService {
    public static final String PREFIX = "get_pat_";

    private final ApiTokenMapper mapper;
    private final Crypto crypto;

    public record Issued(ApiToken token, String plain) {}

    public Issued issue(String spaceId, Long userId, String name, Integer days) {
        String plain = PREFIX + crypto.randomToken(30);
        ApiToken t = new ApiToken();
        t.setSpaceId(spaceId);
        t.setUserId(userId);
        t.setName(name);
        t.setPrefix(plain.substring(0, PREFIX.length() + 6));
        t.setTokenHash(sha256(plain));
        t.setScope("mcp");
        t.setRevoked(false);
        if (days != null && days > 0) t.setExpiresAt(LocalDateTime.now().plusDays(days));
        mapper.insert(t);
        return new Issued(mapper.selectById(t.getId()), plain);
    }

    /** 校验令牌，返回登记信息；无效、已吊销、已过期时抛 401 */
    public ApiToken verify(String plain) {
        ApiToken t = plain == null ? null : mapper.selectOne(new LambdaQueryWrapper<ApiToken>()
                .eq(ApiToken::getTokenHash, sha256(plain)).last("limit 1"));
        if (t == null || Boolean.TRUE.equals(t.getRevoked())) throw new BizException(401, "访问令牌无效或已吊销");
        LocalDateTime now = LocalDateTime.now();
        if (t.getExpiresAt() != null && t.getExpiresAt().isBefore(now)) throw new BizException(401, "访问令牌已过期");
        // 最近使用时间：一分钟内只写一次，免得每次调用都更新
        if (t.getLastUsedAt() == null || t.getLastUsedAt().isBefore(now.minusMinutes(1))) {
            ApiToken u = new ApiToken();
            u.setId(t.getId());
            u.setLastUsedAt(now);
            mapper.updateById(u);
        }
        return t;
    }

    public static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
