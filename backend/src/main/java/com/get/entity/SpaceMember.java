package com.get.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import com.get.common.JsonNodeTypeHandler;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName(value = "space_member", autoResultMap = true)
public class SpaceMember {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String spaceId;
    private Long userId;
    private String roleCode;
    /** 成员数据属性，如 {"seller_id":"10023"}，供 Harness 行级过滤模板引用 */
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode attrs;
    private LocalDateTime joinedAt;
}
