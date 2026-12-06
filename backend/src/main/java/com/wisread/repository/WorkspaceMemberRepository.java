package com.wisread.repository;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wisread.entity.WorkspaceMember;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;
import java.util.Optional;

/**
 * Workspace 成员关系（WorkspaceMember）的数据访问接口。
 * 成员资格实时校验的唯一数据源（需求文档 3.4）。
 * 基于 MyBatis-Plus，继承自 {@link BaseRepository}。
 */
@Mapper
public interface WorkspaceMemberRepository extends BaseRepository<WorkspaceMember> {

    /**
     * 按 Workspace + 用户查成员关系（越权校验主入口）。
     *
     * @param workspaceId 工作空间 id
     * @param userId      用户 id
     * @return 成员关系 Optional；非成员或已移除（status=0）调用方需再校验
     */
    default Optional<WorkspaceMember> findByWorkspaceIdAndUserId(Long workspaceId, Long userId) {
        return Optional.ofNullable(selectOne(new LambdaQueryWrapper<WorkspaceMember>()
                .eq(WorkspaceMember::getWorkspaceId, workspaceId)
                .eq(WorkspaceMember::getUserId, userId)));
    }

    /**
     * 查询用户加入的全部 Workspace 成员关系（我的空间列表用）。
     *
     * @param userId 用户 id
     * @return 成员关系列表
     */
    default List<WorkspaceMember> findByUserId(Long userId) {
        return selectList(new LambdaQueryWrapper<WorkspaceMember>()
                .eq(WorkspaceMember::getUserId, userId)
                .eq(WorkspaceMember::getStatus, (short) 1));
    }

    /**
     * 统计 Workspace 成员数（配额预留）。
     *
     * @param workspaceId 工作空间 id
     * @return 正常状态成员数
     */
    default long countActiveByWorkspaceId(Long workspaceId) {
        return selectCount(new LambdaQueryWrapper<WorkspaceMember>()
                .eq(WorkspaceMember::getWorkspaceId, workspaceId)
                .eq(WorkspaceMember::getStatus, (short) 1));
    }
}
