package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.Space;
import com.get.entity.SpaceMember;
import com.get.entity.User;
import com.get.mapper.CoreMappers.SpaceMapper;
import com.get.mapper.CoreMappers.SpaceMemberMapper;
import com.get.mapper.CoreMappers.UserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class SpaceService {
    private final SpaceMapper spaceMapper;
    private final SpaceMemberMapper memberMapper;
    private final UserMapper userMapper;
    private final ApplicationEventPublisher publisher;

    /** 创建空间：创建人成为 owner，并同步发布 SpaceCreatedEvent 让各模块写入默认数据 */
    public Space createSpace(Long ownerId, String name, String description, String type) {
        BizException.check(name != null && !name.isBlank(), "空间名称不能为空");
        boolean first = spaceMapper.selectCount(null) == 0;
        Space s = new Space();
        s.setId(Json.uuid());
        s.setName(name.trim());
        s.setDescription(description);
        s.setType(type == null ? "team" : type);
        s.setOwnerId(ownerId);
        spaceMapper.insert(s);

        SpaceMember m = new SpaceMember();
        m.setSpaceId(s.getId());
        m.setUserId(ownerId);
        m.setRoleCode("owner");
        memberMapper.insert(m);

        publisher.publishEvent(new SpaceCreatedEvent(s.getId(), ownerId, first));
        return s;
    }

    /** 列表里展示负责人/创建人：{id, username, displayName, email, avatar} */
    public ObjectNode userBrief(Long userId) {
        if (userId == null) return null;
        User u = userMapper.selectById(userId);
        if (u == null) return null;
        return Json.obj().put("id", u.getId()).put("username", u.getUsername())
                .put("displayName", u.getDisplayName()).put("email", u.getEmail()).put("avatar", u.getAvatar());
    }

    public SpaceMember member(String spaceId, Long userId) {
        if (spaceId == null || userId == null) return null;
        return memberMapper.selectOne(new LambdaQueryWrapper<SpaceMember>()
                .eq(SpaceMember::getSpaceId, spaceId).eq(SpaceMember::getUserId, userId));
    }

    /** 成员数据属性（Harness 行级过滤模板引用），无则返回空对象 */
    public JsonNode memberAttrs(String spaceId, Long userId) {
        SpaceMember m = member(spaceId, userId);
        return m == null || m.getAttrs() == null || !m.getAttrs().isObject() ? Json.obj() : m.getAttrs();
    }
}
