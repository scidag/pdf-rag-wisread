package com.wisread.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.Instant;

/**
 * 配额定义表（quota_defs）的持久化实体（SaaS 阶段二，需求文档 10.2）。
 * 每行描述一条配额上限：workspace_id 非空 = 单 Workspace 额度；workspace_id 为 NULL = Tenant 总额度。
 * 配额判定规则：Workspace 级与 Tenant 总级同时校验，任一超限即拒绝。
 * period 取值：STOCK（存量水位，删除即释放）/ MONTHLY（自然月重置）。
 * 注意：本表在租户拦截器白名单内，隔离由服务层按 tenant_id 显式过滤。
 */
@TableName("quota_defs")
public class QuotaDef {

    // 周期取值：存量水位（当前有效量 vs 上限的实时水位）
    public static final String PERIOD_STOCK = "STOCK";
    // 周期取值：自然月重置
    public static final String PERIOD_MONTHLY = "MONTHLY";

    @TableId(type = IdType.AUTO)
    private Long id; // 主键ID，自增

    private Long tenantId; // 归属租户（tenants.id），非空

    private Long workspaceId; // 可选作用域：NULL = Tenant 总额度；非空 = 单 Workspace 额度

    private String quotaKey; // 配额维度（九个键见 QuotaDefaults）

    private Long limitValue; // 上限值

    private String period; // 周期：STOCK 存量 / MONTHLY 月度

    private Boolean enabled; // 是否启用（false = 该层级不设限）

    @TableField(fill = FieldFill.INSERT)
    private Instant createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private Instant updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public void setTenantId(Long tenantId) {
        this.tenantId = tenantId;
    }

    public Long getWorkspaceId() {
        return workspaceId;
    }

    public void setWorkspaceId(Long workspaceId) {
        this.workspaceId = workspaceId;
    }

    public String getQuotaKey() {
        return quotaKey;
    }

    public void setQuotaKey(String quotaKey) {
        this.quotaKey = quotaKey;
    }

    public Long getLimitValue() {
        return limitValue;
    }

    public void setLimitValue(Long limitValue) {
        this.limitValue = limitValue;
    }

    public String getPeriod() {
        return period;
    }

    public void setPeriod(String period) {
        this.period = period;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
