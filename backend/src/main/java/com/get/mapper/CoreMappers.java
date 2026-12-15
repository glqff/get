package com.get.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.get.entity.Space;
import com.get.entity.SpaceMember;
import com.get.entity.SpaceRole;
import com.get.entity.User;
import org.apache.ibatis.annotations.Mapper;

public final class CoreMappers {
    private CoreMappers() {}

    @Mapper public interface UserMapper extends BaseMapper<User> {}
    @Mapper public interface SpaceMapper extends BaseMapper<Space> {}
    @Mapper public interface SpaceRoleMapper extends BaseMapper<SpaceRole> {}
    @Mapper public interface SpaceMemberMapper extends BaseMapper<SpaceMember> {}
}
