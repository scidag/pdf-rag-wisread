package com.wisread.tenant;

import com.wisread.entity.Tenant;
import com.wisread.entity.User;
import com.wisread.entity.Workspace;
import com.wisread.entity.WorkspaceMember;
import com.wisread.repository.TenantRepository;
import com.wisread.repository.UserRepository;
import com.wisread.repository.WorkspaceMemberRepository;
import com.wisread.repository.WorkspaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 租户开通服务：注册时创建 PERSONAL Tenant + PERSONAL Workspace + OWNER 成员（需求文档 3.1.2）。
 *
 * <p>归属定稿：PERSONAL Tenant 与用户 1:1，PERSONAL Workspace 永远归属该 Tenant，
 * 创建者即 Tenant Owner 与 Workspace Owner。
 */
@Service
public class TenantProvisioningService {

    private static final Logger log = LoggerFactory.getLogger(TenantProvisioningService.class);

    private final TenantRepository tenantRepository;
    private final WorkspaceRepository workspaceRepository;
    private final WorkspaceMemberRepository workspaceMemberRepository;
    private final UserRepository userRepository;

    public TenantProvisioningService(
            TenantRepository tenantRepository,
            WorkspaceRepository workspaceRepository,
            WorkspaceMemberRepository workspaceMemberRepository,
            UserRepository userRepository
    ) {
        this.tenantRepository = tenantRepository;
        this.workspaceRepository = workspaceRepository;
        this.workspaceMemberRepository = workspaceMemberRepository;
        this.userRepository = userRepository;
    }

    /**
     * 为用户开通个人租户与个人空间（注册/存量补建共用）。
     * 幂等：已存在 PERSONAL Workspace 时直接返回，不重复创建。
     *
     * @param user 已落库的用户
     * @return 用户的 PERSONAL Workspace（含 tenant_id）
     */
    @Transactional
    public Workspace provisionPersonalWorkspace(User user) {
        Workspace existing = workspaceRepository.findPersonalByUserId(user.getId()).orElse(null);
        if (existing != null) {
            log.info("个人空间已存在，跳过开通 userId={} workspaceId={}", user.getId(), existing.getId());
            return existing;
        }

        // 1. PERSONAL Tenant（与用户 1:1）
        Tenant tenant = new Tenant();
        tenant.setName("个人租户");
        tenant.setType(Tenant.TYPE_PERSONAL);
        tenant.setOwnerUserId(user.getId());
        tenant.setStatus((short) 1);
        tenantRepository.insert(tenant);

        // 2. PERSONAL Workspace（归属该 Tenant）
        Workspace workspace = new Workspace();
        workspace.setTenantId(tenant.getId());
        workspace.setName("个人空间");
        workspace.setType(Workspace.TYPE_PERSONAL);
        workspace.setCreatedBy(user.getId());
        workspaceRepository.insert(workspace);

        // 3. OWNER 成员关系
        WorkspaceMember member = new WorkspaceMember();
        member.setWorkspaceId(workspace.getId());
        member.setUserId(user.getId());
        member.setRole(WorkspaceMember.ROLE_OWNER);
        member.setStatus((short) 1);
        workspaceMemberRepository.insert(member);

        // 4. 回填用户默认 Workspace
        user.setDefaultWorkspaceId(workspace.getId());
        userRepository.updateById(user);

        log.info("个人租户开通完成 userId={} tenantId={} workspaceId={}",
                user.getId(), tenant.getId(), workspace.getId());
        return workspace;
    }
}
