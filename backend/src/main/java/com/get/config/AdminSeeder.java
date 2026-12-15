package com.get.config;

import com.get.entity.User;
import com.get.mapper.CoreMappers.UserMapper;
import com.get.service.SpaceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 初始管理员（可选）：库里还没有任何用户、且配置了 GET_ADMIN_USERNAME / GET_ADMIN_PASSWORD 时，
 * 启动时创建系统管理员和他的空间（同时触发默认模型、数据源、通道等初始化）。
 * 不配置则保持原有行为：第一个在页面上注册的用户成为系统管理员。
 */
@Slf4j
@Component
@Order(2)
@RequiredArgsConstructor
public class AdminSeeder implements ApplicationRunner {
    private final UserMapper userMapper;
    private final SpaceService spaceService;
    private final AppProperties props;

    @Override
    public void run(ApplicationArguments args) {
        AppProperties.Seed seed = props.getSeed();
        String username = seed.getAdminUsername() == null ? "" : seed.getAdminUsername().trim();
        String password = seed.getAdminPassword() == null ? "" : seed.getAdminPassword();
        if (username.isEmpty() || password.isEmpty()) return;
        if (userMapper.selectCount(null) > 0) return;
        if (!username.matches("^[a-zA-Z][a-zA-Z0-9_.-]{2,31}$") || password.length() < 6) {
            log.warn("GET_ADMIN_USERNAME / GET_ADMIN_PASSWORD 不符合要求（用户名 3-32 位、以字母开头；密码至少 6 位），跳过初始管理员");
            return;
        }
        String name = seed.getAdminName() == null || seed.getAdminName().isBlank() ? "管理员" : seed.getAdminName().trim();
        String email = seed.getAdminEmail() == null || seed.getAdminEmail().isBlank() ? username + "@get.local" : seed.getAdminEmail().trim().toLowerCase();
        User u = new User();
        u.setUsername(username);
        u.setEmail(email);
        u.setDisplayName(name);
        u.setPasswordHash(new BCryptPasswordEncoder().encode(password));
        u.setIsAdmin(true);
        u.setStatus("active");
        u.setLastLoginAt(LocalDateTime.now());
        userMapper.insert(u);
        try {
            spaceService.createSpace(u.getId(), name + " 的空间", "个人空间", "personal");
        } catch (Exception e) {
            log.warn("create space for initial admin failed: {}", e.getMessage());
        }
        log.info("initial admin '{}' created", username);
    }
}
