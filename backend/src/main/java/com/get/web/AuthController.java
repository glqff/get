package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.get.auth.TokenService;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.R;
import com.get.entity.User;
import com.get.mapper.CoreMappers.UserMapper;
import com.get.service.SpaceService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 账号：注册 / 登录 / 个人信息（含主题偏好 prefs）/ 搜索用户 */
@Slf4j
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {
    private final UserMapper userMapper;
    private final TokenService tokenService;
    private final SpaceService spaceService;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    @Data
    public static class RegisterReq {
        @NotBlank(message = "不能为空")
        @Pattern(regexp = "^[a-zA-Z][a-zA-Z0-9_.-]{2,31}$", message = "须以字母开头，3-32 位字母、数字、下划线、点或横线")
        private String username;
        @NotBlank(message = "不能为空")
        @Email(message = "格式不正确")
        @Size(max = 128, message = "最长 128 个字符")
        private String email;
        @NotBlank(message = "不能为空")
        @Size(max = 32, message = "最长 32 个字符")
        private String displayName;
        @NotBlank(message = "不能为空")
        @Size(min = 6, max = 64, message = "长度需为 6-64 位")
        private String password;
    }

    @Data
    public static class LoginReq {
        @NotBlank(message = "不能为空")
        private String account;
        @NotBlank(message = "不能为空")
        private String password;
    }

    @Data
    public static class ProfileReq {
        @Size(max = 32, message = "最长 32 个字符")
        private String displayName;
        @Size(max = 512, message = "最长 512 个字符")
        private String avatar;
        private String oldPassword;
        @Size(min = 6, max = 64, message = "长度需为 6-64 位")
        private String newPassword;
        /** 主题设置 {theme, preset, font, radius} */
        private JsonNode prefs;
    }

    @PostMapping("/register")
    public R<Map<String, Object>> register(@Valid @RequestBody RegisterReq req) {
        String username = req.getUsername().trim();
        String email = req.getEmail().trim().toLowerCase();
        BizException.check(userMapper.selectCount(new LambdaQueryWrapper<User>().eq(User::getUsername, username)) == 0, "用户名已被注册");
        BizException.check(userMapper.selectCount(new LambdaQueryWrapper<User>().eq(User::getEmail, email)) == 0, "邮箱已被注册");
        // 第一个注册用户自动成为平台系统管理员
        boolean first = userMapper.selectCount(null) == 0;
        User u = new User();
        u.setUsername(username);
        u.setEmail(email);
        u.setDisplayName(req.getDisplayName().trim());
        u.setPasswordHash(encoder.encode(req.getPassword()));
        u.setIsAdmin(first);
        u.setStatus("active");
        u.setLastLoginAt(LocalDateTime.now());
        userMapper.insert(u);
        // 每个用户注册后拥有一个个人空间（同时触发默认 Agent / 记忆库 / Harness / Skill 等初始化）
        try {
            spaceService.createSpace(u.getId(), u.getDisplayName() + " 的空间", "个人空间", "personal");
        } catch (Exception e) {
            log.warn("create personal space for user {} failed: {}", u.getId(), e.getMessage());
        }
        return R.ok(session(u.getId()));
    }

    @PostMapping("/login")
    public R<Map<String, Object>> login(@Valid @RequestBody LoginReq req) {
        String account = req.getAccount().trim();
        User u = userMapper.selectOne(new LambdaQueryWrapper<User>()
                .eq(User::getUsername, account).or().eq(User::getEmail, account.toLowerCase()).last("limit 1"));
        if (u == null || !encoder.matches(req.getPassword(), u.getPasswordHash())) throw new BizException("账号或密码错误");
        BizException.check("active".equals(u.getStatus()), "账号已停用");
        u.setLastLoginAt(LocalDateTime.now());
        userMapper.updateById(u);
        return R.ok(session(u.getId()));
    }

    @GetMapping("/me")
    public R<User> me() {
        return R.ok(userMapper.selectById(UserContext.userId()));
    }

    @PutMapping("/me")
    public R<User> updateMe(@Valid @RequestBody ProfileReq req) {
        User u = userMapper.selectById(UserContext.userId());
        if (u == null) throw new BizException(401, "账号不存在");
        if (req.getDisplayName() != null && !req.getDisplayName().isBlank()) u.setDisplayName(req.getDisplayName().trim());
        if (req.getAvatar() != null) u.setAvatar(req.getAvatar());
        if (req.getNewPassword() != null && !req.getNewPassword().isEmpty()) {
            BizException.check(req.getOldPassword() != null && encoder.matches(req.getOldPassword(), u.getPasswordHash()), "原密码错误");
            u.setPasswordHash(encoder.encode(req.getNewPassword()));
        }
        if (req.getPrefs() != null && !req.getPrefs().isNull()) {
            BizException.check(req.getPrefs().isObject(), "prefs 必须是 JSON 对象");
            BizException.check(Json.write(req.getPrefs()).length() <= 4000, "prefs 内容过大");
            u.setPrefs(req.getPrefs());
        }
        userMapper.updateById(u);
        return R.ok(userMapper.selectById(u.getId()));
    }

    /** 搜索用户：用于添加空间成员 */
    @GetMapping("/users")
    public R<List<User>> searchUsers(@RequestParam(defaultValue = "") String q) {
        LambdaQueryWrapper<User> w = new LambdaQueryWrapper<User>().eq(User::getStatus, "active");
        String kw = q.trim();
        if (!kw.isEmpty()) {
            w.and(x -> x.like(User::getUsername, kw).or().like(User::getDisplayName, kw).or().like(User::getEmail, kw));
        }
        List<User> users = userMapper.selectList(w.orderByAsc(User::getId).last("limit 20"));
        users.forEach(x -> x.setPrefs(null));
        return R.ok(users);
    }

    private Map<String, Object> session(Long userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("token", tokenService.issue(userId));
        m.put("user", userMapper.selectById(userId));
        return m;
    }
}
