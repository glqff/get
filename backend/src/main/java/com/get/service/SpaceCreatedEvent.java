package com.get.service;

/**
 * 空间创建事件（同步发布）。各模块用 @EventListener 写入自己的默认数据：
 * 两类 Agent、两类记忆库、默认 Harness 规则、内置 Skill；first=true（全平台第一个空间）时再写入
 * 环境变量里配置的模型网关、飞书通道和数据源。监听器内部自行 try/catch，不要影响空间创建。
 */
public record SpaceCreatedEvent(String spaceId, Long ownerId, boolean first) {
}
