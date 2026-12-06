package com.wisread.config;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import com.wisread.tenant.TenantContext;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Set;

/**
 * MyBatis-Plus 插件配置：全局租户拦截器（需求文档 3.5，第二层保护）。
 *
 * <p>对未列入白名单的业务表自动注入 {@code tenant_id = ?} 条件，
 * 防止遗漏租户条件的查询越权。服务层的显式过滤仍是第一道防线，
 * 本拦截器作为兜底。
 *
 * <p>白名单（不注入 tenant_id）：
 * <ul>
 *   <li>主数据/认证表：users、user_sessions、tenants、workspaces、workspace_members；</li>
 *   <li>messages / answer_sources / document_jobs：无 tenant_id 列（经父级推导，见 V12），
 *       但父级查询（conversations/documents）已被注入，间接隔离；</li>
 *   <li>Flyway 内部表。</li>
 * </ul>
 *
 * <p>无上下文的系统路径（定时卡死恢复等）须用 {@link TenantContext#runIgnored}
 * 显式声明，此时所有表跳过注入并记录 WARN。
 */
@Configuration
public class MybatisPlusConfig {

    private static final Logger log = LoggerFactory.getLogger(MybatisPlusConfig.class);

    /** 不参与租户注入的表白名单（小写）。 */
    private static final Set<String> IGNORED_TABLES = Set.of(
            "users", "user_sessions",
            "tenants", "workspaces", "workspace_members",
            "messages", "answer_sources", "document_jobs",
            // 阶段二：配置中心 / 配额 / 模型注册表（跨租户管理表，隔离由服务层按 tenant_id 显式过滤）
            "platform_config", "tenant_config", "resource_config",
            "config_change_logs", "quota_defs", "model_registry",
            "embedding_rebuild_jobs",
            "flyway_schema_history"
    );

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new TenantLineInnerInterceptor(new TenantLineHandler() {
            @Override
            public Expression getTenantId() {
                Long tenantId = TenantContext.getTenantId();
                if (tenantId == null) {
                    // 理论上被 ignoreTable 拦住；走到这里说明系统路径漏包 runIgnored
                    log.error("租户拦截器要求 tenant_id 但 TenantContext 缺失，请检查无上下文调用链是否包裹 TenantContext.runIgnored");
                    throw new IllegalStateException("TenantContext missing for tenant-aware SQL");
                }
                return new LongValue(tenantId);
            }

            @Override
            public boolean ignoreTable(String tableName) {
                if (TenantContext.isIgnored()) {
                    log.debug("系统路径跳过租户注入 table={}", tableName);
                    return true;
                }
                String lower = tableName == null ? "" : tableName.toLowerCase();
                // 去掉可能的 schema 前缀
                int dot = lower.lastIndexOf('.');
                if (dot >= 0) {
                    lower = lower.substring(dot + 1);
                }
                return IGNORED_TABLES.contains(lower);
            }
        }));
        return interceptor;
    }
}
