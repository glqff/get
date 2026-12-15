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

/**
 * 每个空间固定有两个内置 Agent：chatbi=问数主 Agent（只读记忆） / memory=记忆 Agent（唯一可写大模型记忆库），不能删除；
 * 另外可以自己添加扩展 Agent（kind=custom，目前是审核 Agent：挂在问数链路的某个环节上把关，不通过就打回给主 Agent 重写）。
 */
@Data
@TableName(value = "agent", autoResultMap = true)
public class Agent {
    @TableId(type = IdType.INPUT)
    private String id;
    private String spaceId;
    private String name;
    private String identifier;
    /** chatbi / memory / custom */
    private String kind;
    private String description;
    private String status;
    private Integer version;
    /** providerKey/modelId，空=空间默认模型 */
    private String modelRef;
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode config;
    private LocalDateTime createdAt;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
