package com.wisread.tenant;

/**
 * 租户上下文（ThreadLocal）。
 *
 * <p>PC 端每个业务请求经 {@link WorkspaceContextInterceptor} 解析出
 * 「userId + tenantId + workspaceId + 空间角色」后写入本上下文，
 * 供服务层写入 tenant_id / workspace_id 与查询过滤使用。
 *
 * <p>约定：
 * <ul>
 *   <li>仅在 HTTP 请求线程有效，请求结束由拦截器 {@code afterCompletion} 清理；</li>
 *   <li>异步任务通过 {@code AsyncConfig} 的 TaskDecorator 复制上下文；</li>
 *   <li>无请求上下文的后台任务（定时卡死恢复等）必须使用
 *       {@link #runIgnored(Runnable)} 包裹，显式声明绕过 MyBatis-Plus
 *       租户拦截器（内部按主键/父级操作，不涉及跨租户查询）。</li>
 * </ul>
 */
public final class TenantContext {

    /**
     * 当前请求的工作空间上下文。
     *
     * @param userId      当前登录用户
     * @param tenantId    Workspace 归属租户（服务端从 Workspace 主数据推导）
     * @param workspaceId 当前工作空间
     * @param memberRole  空间内角色（OWNER / MEMBER）
     */
    public record WorkspaceContext(long userId, long tenantId, long workspaceId, String memberRole) {
    }

    private static final ThreadLocal<WorkspaceContext> CONTEXT = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IGNORE_TENANT = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private TenantContext() {
    }

    /** 写入上下文（仅拦截器/异步装饰器调用）。 */
    public static void set(WorkspaceContext context) {
        CONTEXT.set(context);
    }

    /** 读取当前上下文；无请求上下文（异步/定时）时返回 null。 */
    public static WorkspaceContext get() {
        return CONTEXT.get();
    }

    /**
     * 要求上下文必须存在并返回；供 Controller 发起的业务写路径使用。
     * 上下文缺失说明调用链未经拦截器（编程错误），直接抛出。
     */
    public static WorkspaceContext require() {
        WorkspaceContext context = CONTEXT.get();
        if (context == null) {
            throw new IllegalStateException("TenantContext 未初始化：业务写路径必须在 Workspace 上下文中执行");
        }
        return context;
    }

    /** 当前 tenantId；无上下文返回 null。 */
    public static Long getTenantId() {
        WorkspaceContext context = CONTEXT.get();
        return context == null ? null : context.tenantId();
    }

    /** 当前 workspaceId；无上下文返回 null。 */
    public static Long getWorkspaceId() {
        WorkspaceContext context = CONTEXT.get();
        return context == null ? null : context.workspaceId();
    }

    /** 清理请求上下文（拦截器 afterCompletion 调用，防止线程复用串数据）。 */
    public static void clear() {
        CONTEXT.remove();
        IGNORE_TENANT.remove();
    }

    /**
     * 在「忽略租户过滤」作用域内执行（定时任务/系统运维路径）。
     * MyBatis-Plus 租户拦截器对该作用域内的所有 SQL 跳过 tenant_id 注入。
     */
    public static void runIgnored(Runnable action) {
        IGNORE_TENANT.set(Boolean.TRUE);
        try {
            action.run();
        } finally {
            IGNORE_TENANT.set(Boolean.FALSE);
        }
    }

    /** 是否处于忽略租户过滤作用域（MyBatis-Plus 拦截器读取）。 */
    public static boolean isIgnored() {
        return Boolean.TRUE.equals(IGNORE_TENANT.get());
    }
}
