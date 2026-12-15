package com.get.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.get.entity.OpenEntities.ApiToken;
import com.get.entity.OpenEntities.CliTool;
import org.apache.ibatis.annotations.Mapper;

/** 对外开放相关表的 Mapper：访问令牌、CLI 工具 */
public final class OpenMappers {
    private OpenMappers() {}

    @Mapper public interface ApiTokenMapper extends BaseMapper<ApiToken> {}
    @Mapper public interface CliToolMapper extends BaseMapper<CliTool> {}
}
