package com.wisread.controller;

import com.wisread.dto.QuotaUsageResponse;
import com.wisread.quota.QuotaService;
import com.wisread.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 配额自查控制器（SaaS 阶段二，需求文档 10.5，PC 端用量页）。
 * 基础路径：/api/v1/quotas。所有接口均需登录，且经 WorkspaceContextInterceptor
 * 解析出「userId + tenantId + workspaceId」上下文。
 */
@RestController
@RequestMapping("/api/v1/quotas")
public class QuotaController {

    private static final Logger log = LoggerFactory.getLogger(QuotaController.class);

    private final QuotaService quotaService;

    public QuotaController(QuotaService quotaService) {
        this.quotaService = quotaService;
    }

    /**
     * GET /api/v1/quotas：查询当前 Workspace 上下文下全部九个配额键的用量视图。
     * 返回 {quotaKey, used, limit, period, resetTime} 列表：
     * 用量按当前 Workspace 口径统计（workspace_count 天然为 Tenant 口径），
     * 上限按「Workspace 级定义 → Tenant 总级定义 → 内置默认」解析。
     */
    @GetMapping
    public ResponseEntity<List<QuotaUsageResponse>> list(Authentication authentication) {
        TenantContext.WorkspaceContext context = TenantContext.require();
        List<QuotaUsageResponse> quotas = quotaService.listWorkspaceQuotas(context.tenantId(), context.workspaceId());
        log.info("配额自查接口响应 userId={} tenantId={} workspaceId={} keys={}",
                authentication.getPrincipal(), context.tenantId(), context.workspaceId(),
                quotas.stream().map(QuotaUsageResponse::quotaKey).toList());
        return ResponseEntity.ok(quotas);
    }
}
