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
@TableName(value = "space_role", autoResultMap = true)
public class SpaceRole {
    @TableId(type = IdType.AUTO)
    private Long id;
    /** NULL 表示系统内置角色 */
    private String spaceId;
    private String code;
    private String name;
    private String description;
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode permissions;
    private Boolean isSystem;
    /** 空间里删掉的系统角色（只出现在空间的覆盖记录上）：这个空间不显示、不能再分配，可以恢复 */
    private Boolean hidden;
    private LocalDateTime createdAt;
}
