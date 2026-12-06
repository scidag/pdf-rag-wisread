package com.wisread.repository;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wisread.entity.Workspace;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;
import java.util.Optional;

/**
 * 工作空间（Workspace）的数据访问接口。
 * 基于 MyBatis-Plus，继承自 {@link BaseRepository}。
 */
@Mapper
public interface WorkspaceRepository extends BaseRepository<Workspace> {

    /**
     * 查询用户创建的 PERSONAL Workspace（注册 provisioning 与默认空间解析用）。
     *
     * @param userId 用户 id
     * @return 该用户的个人空间 Optional；不存在则为空
     */
    default Optional<Workspace> findPersonalByUserId(Long userId) {
        return Optional.ofNullable(selectOne(new LambdaQueryWrapper<Workspace>()
                .eq(Workspace::getCreatedBy, userId)
                .eq(Workspace::getType, Workspace.TYPE_PERSONAL)
                .isNull(Workspace::getDeletedAt)));
    }

    /**
     * 查询用户可见（未被软删）的 Workspace 列表，按创建时间升序。
     * 注意：可见性还需结合 workspace_members 判定，本方法仅按创建人维度查询。
     *
     * @param userId 用户 id
     * @return Workspace 列表
     */
    default List<Workspace> findByCreatedBy(Long userId) {
        return selectList(new LambdaQueryWrapper<Workspace>()
                .eq(Workspace::getCreatedBy, userId)
                .isNull(Workspace::getDeletedAt)
                .orderByAsc(Workspace::getCreatedAt));
    }
}
