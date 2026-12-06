package com.wisread.tenant;

import com.wisread.entity.Tenant;
import com.wisread.entity.User;
import com.wisread.entity.Workspace;
import com.wisread.entity.WorkspaceMember;
import com.wisread.exception.ApiException;
import com.wisread.repository.TenantRepository;
import com.wisread.repository.UserRepository;
import com.wisread.repository.WorkspaceMemberRepository;
import com.wisread.repository.WorkspaceRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Workspace 上下文拦截器（需求文档 3.4 TenantContext 建立流程）。
 *
 * <p>每个业务请求：
 * <ol>
 *   <li>从 {@code X-Workspace-Id} 请求头读取目标 Workspace（缺省回退 users.default_workspace_id）；</li>
 *   <li>校验 Workspace 存在且未删除、用户为有效成员（status=1）、租户未禁用；</li>
 *   <li>建立 {@link TenantContext}；</li>
 *   <li>请求结束 {@code afterCompletion} 清理，防止线程复用串数据。</li>
 * </ol>
 *
 * <p>安全约定：
 * <ul>
 *   <li>JWT 中的 workspaceId 只表示默认 Workspace，不作为权限依据；权限一律实时查 workspace_members；</li>
 *   <li>越权/资源不存在统一返回 404，避免泄露资源存在性（v3.1 策略变更）；</li>
 *   <li>users.status 已由 {@code JwtAuthenticationFilter} 实时校验，本拦截器补 tenants.status。</li>
 * </ul>
 */
@Component
public class WorkspaceContextInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceContextInterceptor.class);

    /** 目标 Workspace 请求头。 */
    public static final String WORKSPACE_HEADER = "X-Workspace-Id";

    private final UserRepository userRepository;
    private final WorkspaceRepository workspaceRepository;
    private final WorkspaceMemberRepository workspaceMemberRepository;
    private final TenantRepository tenantRepository;

    public WorkspaceContextInterceptor(
            UserRepository userRepository,
            WorkspaceRepository workspaceRepository,
            WorkspaceMemberRepository workspaceMemberRepository,
            TenantRepository tenantRepository
    ) {
        this.userRepository = userRepository;
        this.workspaceRepository = workspaceRepository;
        this.workspaceMemberRepository = workspaceMemberRepository;
        this.tenantRepository = tenantRepository;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // 未认证请求（认证端点/匿名）不建上下文，交给 Security 层处理
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof UsernamePasswordAuthenticationToken token)
                || !(token.getPrincipal() instanceof Long userId)) {
            return true;
        }

        User user = userRepository.findById(userId).orElse(null);
        if (user == null || user.getStatus() == null || user.getStatus() != 1) {
            // JWT 过滤器已实时校验过，这里是双保险（如请求期间被禁用）
            log.warn("Workspace 上下文建立失败：用户不存在或已禁用 userId={}", userId);
            throw new ApiException(HttpStatus.NOT_FOUND, "resource not found");
        }

        // 目标 Workspace：请求头优先，缺省回退默认 Workspace
        Long workspaceId = parseWorkspaceId(request);
        Workspace workspace;
        if (workspaceId != null) {
            workspace = workspaceRepository.findById(workspaceId).orElse(null);
            if (workspace == null || workspace.getDeletedAt() != null) {
                log.info("Workspace 上下文建立失败：空间不存在或已删除 userId={} workspaceId={}", userId, workspaceId);
                throw new ApiException(HttpStatus.NOT_FOUND, "resource not found");
            }
        } else {
            workspace = user.getDefaultWorkspaceId() == null
                    ? null
                    : workspaceRepository.findById(user.getDefaultWorkspaceId()).orElse(null);
            if (workspace == null || workspace.getDeletedAt() != null) {
                log.error("Workspace 上下文建立失败：用户无可用默认空间 userId={}", userId);
                throw new ApiException(HttpStatus.NOT_FOUND, "resource not found");
            }
        }

        // 成员资格实时校验（唯一权限依据）
        WorkspaceMember member = workspaceMemberRepository
                .findByWorkspaceIdAndUserId(workspace.getId(), userId).orElse(null);
        if (member == null || member.getStatus() == null || member.getStatus() != 1) {
            log.info("Workspace 越权拦截：非有效成员 userId={} workspaceId={}", userId, workspace.getId());
            // 越权统一 404，不泄露空间存在性
            throw new ApiException(HttpStatus.NOT_FOUND, "resource not found");
        }

        // 租户状态实时校验
        Tenant tenant = tenantRepository.findById(workspace.getTenantId()).orElse(null);
        if (tenant == null || tenant.getStatus() == null || tenant.getStatus() != 1) {
            log.warn("Workspace 上下文建立失败：租户不存在或已禁用 userId={} tenantId={}",
                    userId, workspace.getTenantId());
            throw new ApiException(HttpStatus.NOT_FOUND, "resource not found");
        }

        TenantContext.set(new TenantContext.WorkspaceContext(
                userId, tenant.getId(), workspace.getId(), member.getRole()));
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        // 防止 Tomcat 线程复用导致租户上下文串数据
        TenantContext.clear();
    }

    private Long parseWorkspaceId(HttpServletRequest request) {
        String header = request.getHeader(WORKSPACE_HEADER);
        if (header == null || header.isBlank()) {
            return null;
        }
        try {
            long value = Long.parseLong(header.trim());
            return value > 0 ? value : null;
        } catch (NumberFormatException exception) {
            log.debug("X-Workspace-Id 非法：{}，回退默认空间", header);
            return null;
        }
    }
}
