package com.wisread.quota;

import com.wisread.dto.QuotaUsageResponse;
import com.wisread.entity.ModelRegistry;
import com.wisread.entity.QuotaDef;
import com.wisread.entity.UsageLog;
import com.wisread.exception.QuotaExceededException;
import com.wisread.repository.ModelRegistryRepository;
import com.wisread.repository.QuotaDefRepository;
import com.wisread.repository.UsageLogRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 配额引擎实现（SaaS 阶段二，需求文档 10.1 ~ 10.7）。
 *
 * <p>实现要点：
 * <ul>
 *   <li>预检：Workspace 级 + Tenant 总级双层校验，任一超限抛 {@link QuotaExceededException}；
 *       quota_defs 无记录回退 {@link QuotaDefaults} 内置默认额度，enabled=false 的层级视为不设限。</li>
 *   <li>用量统计：系统级口径走 JdbcTemplate 原生 SQL（显式携带 tenant_id 过滤，绕开
 *       MyBatis-Plus 租户拦截器的上下文依赖）；存量键按"当前有效量"实时水位统计（软删/删除即释放），
 *       月度键按自然月（当月 1 号 00:00 起）累计；token 统计仅计 token_type 非空的记录。</li>
 *   <li>计量：{@code REQUIRES_NEW} 独立事务写入 usage_logs，写入失败仅告警不影响 AI 主流程；
 *       成本按 model_registry 单价（每 1K token）估算，未登记模型 cost 为 NULL 并告警一次。</li>
 * </ul>
 */
@Service
public class QuotaServiceImpl implements QuotaService {

    private static final Logger log = LoggerFactory.getLogger(QuotaServiceImpl.class);

    // workspace_count：该 Tenant 下 TEAM 类型未删除数（删除即释放）
    private static final String SQL_TEAM_WORKSPACE_COUNT =
            "SELECT COUNT(*) FROM workspaces WHERE tenant_id = ? AND type = 'TEAM' AND deleted_at IS NULL";

    // kb_count：按空间/租户未软删知识库数
    private static final String SQL_KB_COUNT =
            "SELECT COUNT(*) FROM knowledge_bases WHERE tenant_id = ?%WS% AND deleted_at IS NULL";

    // project_count：按空间/租户未软删项目数
    private static final String SQL_PROJECT_COUNT =
            "SELECT COUNT(*) FROM projects WHERE tenant_id = ?%WS% AND deleted_at IS NULL";

    // document_count：项目链（documents，物理删除即释放）+ 知识库链（knowledge_documents，随 KB 软删释放）
    // 注意：JOIN 两侧表均有 workspace_id 列，过滤条件必须用表别名限定，否则 PG 报 ambiguous
    private static final String SQL_DOCUMENT_COUNT = """
            SELECT (SELECT COUNT(*) FROM documents d WHERE d.tenant_id = ?%WS1%)
                 + (SELECT COUNT(*) FROM knowledge_documents kd
                    JOIN knowledge_bases kb ON kb.id = kd.knowledge_base_id
                    WHERE kd.tenant_id = ?%WS2% AND kb.deleted_at IS NULL)
            """;

    // chunk_count：项目链分块 + 知识库链分块（随所属文档/KB 释放）
    private static final String SQL_CHUNK_COUNT = """
            SELECT (SELECT COUNT(*) FROM document_chunks c WHERE c.tenant_id = ?%WS1%)
                 + (SELECT COUNT(*) FROM knowledge_chunks kc
                    JOIN knowledge_bases kb ON kb.id = kc.knowledge_base_id
                    WHERE kc.tenant_id = ?%WS2% AND kb.deleted_at IS NULL)
            """;

    // storage_bytes：MinIO 实际占用（项目链 + 知识库链文件字节合计）
    private static final String SQL_STORAGE_BYTES = """
            SELECT COALESCE((SELECT SUM(d.file_size) FROM documents d WHERE d.tenant_id = ?%WS1%), 0)
                 + COALESCE((SELECT SUM(kd.file_size) FROM knowledge_documents kd
                             JOIN knowledge_bases kb ON kb.id = kd.knowledge_base_id
                             WHERE kd.tenant_id = ?%WS2% AND kb.deleted_at IS NULL), 0)
            """;

    // question_count：当月（自然月）问答次数
    private static final String SQL_QUESTION_COUNT =
            "SELECT COUNT(*) FROM chat_logs WHERE tenant_id = ?%WS% AND created_at >= ?";

    // llm_tokens / embedding_tokens：当月 usage_logs 按 token_type 合计（token_type 为 NULL 的存量行不计）
    private static final String SQL_MONTHLY_TOKENS = """
            SELECT COALESCE(SUM(COALESCE(input_tokens, 0) + COALESCE(output_tokens, 0)), 0)
            FROM usage_logs
            WHERE token_type = ? AND tenant_id = ?%WS% AND created_at >= ?
            """;

    private final QuotaDefRepository quotaDefRepository;
    private final ModelRegistryRepository modelRegistryRepository;
    private final UsageLogRepository usageLogRepository;
    private final JdbcTemplate jdbcTemplate;

    /** 已告警过"未登记模型"的缓存（防刷屏：同一模型只告警一次）。 */
    private final Set<String> warnedUnknownModels = ConcurrentHashMap.newKeySet();

    public QuotaServiceImpl(
            QuotaDefRepository quotaDefRepository,
            ModelRegistryRepository modelRegistryRepository,
            UsageLogRepository usageLogRepository,
            JdbcTemplate jdbcTemplate
    ) {
        this.quotaDefRepository = quotaDefRepository;
        this.modelRegistryRepository = modelRegistryRepository;
        this.usageLogRepository = usageLogRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 配额预检：Workspace 级与 Tenant 总级都校验，任一超限即拒绝（需求文档 10.2 / 10.4）。
     */
    @Override
    public void checkQuota(Long tenantId, Long workspaceId, String quotaKey, long requestedDelta) {
        if (requestedDelta <= 0) {
            return;
        }
        if (workspaceId != null) {
            checkScope(tenantId, workspaceId, quotaKey, requestedDelta, "WORKSPACE");
        }
        // Tenant 总级（workspaceId=null 口径）兜底校验
        checkScope(tenantId, null, quotaKey, requestedDelta, "TENANT");
    }

    /**
     * 单层级预检：读取该层级 quota_defs，缺省回退内置默认额度，超限抛 QuotaExceededException。
     */
    private void checkScope(Long tenantId, Long scopeWorkspaceId, String quotaKey, long delta, String scopeLabel) {
        QuotaDef def = quotaDefRepository
                .findByTenantIdAndWorkspaceIdAndQuotaKey(tenantId, scopeWorkspaceId, quotaKey)
                .orElse(null);
        if (def != null && !Boolean.TRUE.equals(def.getEnabled())) {
            // enabled=false：该层级显式不设限
            log.debug("配额定义已停用，跳过该层级校验 tenantId={} workspaceId={} quotaKey={} scope={}",
                    tenantId, scopeWorkspaceId, quotaKey, scopeLabel);
            return;
        }
        long limit = def != null ? def.getLimitValue() : QuotaDefaults.defaultLimit(quotaKey);
        String period = def != null && def.getPeriod() != null ? def.getPeriod() : QuotaDefaults.periodOf(quotaKey);
        long used = getCurrentUsage(tenantId, scopeWorkspaceId, quotaKey);
        log.debug("配额预检 scope={} tenantId={} workspaceId={} quotaKey={} used={} delta={} limit={} period={}",
                scopeLabel, tenantId, scopeWorkspaceId, quotaKey, used, delta, limit, period);
        if (used + delta > limit) {
            Instant resetTime = QuotaDef.PERIOD_MONTHLY.equals(period) ? nextMonthStart() : null;
            log.warn("配额预检超限 scope={} tenantId={} workspaceId={} quotaKey={} used={} delta={} limit={} period={}",
                    scopeLabel, tenantId, scopeWorkspaceId, quotaKey, used, delta, limit, period);
            throw new QuotaExceededException(quotaKey, used, limit, period, resetTime,
                    QuotaDefaults.displayName(quotaKey) + "配额不足（已用 " + used + " / 上限 " + limit + "）");
        }
    }

    /**
     * 计量：独立事务写入 usage_logs，失败仅告警（旁路数据不拖累 AI 主流程）。
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordUsage(UsageRecord record) {
        try {
            UsageLog usageLog = new UsageLog();
            usageLog.setUserId(record.userId());
            usageLog.setTenantId(record.tenantId());
            usageLog.setWorkspaceId(record.workspaceId());
            usageLog.setKnowledgeBaseId(record.knowledgeBaseId());
            usageLog.setProjectId(record.projectId());
            usageLog.setRequestId(record.requestId());
            usageLog.setTokenType(record.tokenType());
            usageLog.setModel(record.model());
            usageLog.setInputTokens(record.inputTokens());
            usageLog.setOutputTokens(record.outputTokens());
            usageLog.setCostEstimate(estimateCost(record));
            usageLogRepository.insert(usageLog);
            log.info("用量计量写入完成 usageLogId={} userId={} tenantId={} workspaceId={} tokenType={} model={} inputTokens={} outputTokens={}",
                    usageLog.getId(), record.userId(), record.tenantId(), record.workspaceId(),
                    record.tokenType(), record.model(), record.inputTokens(), record.outputTokens());
        } catch (RuntimeException exception) {
            log.warn("用量计量写入失败（不影响 AI 主流程） userId={} tokenType={} model={} inputTokens={} outputTokens={}",
                    record.userId(), record.tokenType(), record.model(), record.inputTokens(), record.outputTokens(),
                    exception);
        }
    }

    /**
     * 成本估算：LLM = 输入成本 + 输出成本；Embedding = Token 数 × 单价（每 1K token，需求文档 10.7）。
     * 模型未登记时返回 NULL（cost_estimate 可空），同一模型仅告警一次防刷屏。
     */
    private BigDecimal estimateCost(UsageRecord record) {
        String modelType = QuotaDefaults.TOKEN_TYPE_EMBEDDING.equals(record.tokenType())
                ? ModelRegistry.TYPE_EMBEDDING
                : ModelRegistry.TYPE_CHAT;
        ModelRegistry registry = modelRegistryRepository
                .findByModelTypeAndModelName(modelType, record.model())
                .orElse(null);
        if (registry == null) {
            if (warnedUnknownModels.add(record.model())) {
                log.warn("模型未在 model_registry 登记，cost_estimate 记为 NULL model={} modelType={}",
                        record.model(), modelType);
            }
            return null;
        }
        BigDecimal cost = BigDecimal.ZERO;
        if (registry.getPriceInput() != null) {
            cost = cost.add(perKTokenCost(record.inputTokens(), registry.getPriceInput()));
        }
        if (registry.getPriceOutput() != null) {
            cost = cost.add(perKTokenCost(record.outputTokens(), registry.getPriceOutput()));
        }
        return cost;
    }

    /** 每 1K token 成本 = token 数 × 单价 / 1000，保留 6 位小数（对齐 NUMERIC(12,6)）。 */
    private static BigDecimal perKTokenCost(int tokens, BigDecimal unitPrice) {
        return BigDecimal.valueOf(tokens)
                .multiply(unitPrice)
                .divide(BigDecimal.valueOf(1000), 6, RoundingMode.HALF_UP);
    }

    /**
     * 当前用量查询：STOCK 为实时水位，MONTHLY 为自然月累计。
     */
    @Override
    public long getCurrentUsage(Long tenantId, Long workspaceId, String quotaKey) {
        long used = switch (quotaKey) {
            case QuotaDefaults.KEY_WORKSPACE_COUNT -> statWorkspaceCount(tenantId);
            case QuotaDefaults.KEY_KB_COUNT -> statKbCount(tenantId, workspaceId);
            case QuotaDefaults.KEY_PROJECT_COUNT -> statProjectCount(tenantId, workspaceId);
            case QuotaDefaults.KEY_DOCUMENT_COUNT -> statDocumentCount(tenantId, workspaceId);
            case QuotaDefaults.KEY_CHUNK_COUNT -> statChunkCount(tenantId, workspaceId);
            case QuotaDefaults.KEY_STORAGE_BYTES -> statStorageBytes(tenantId, workspaceId);
            case QuotaDefaults.KEY_QUESTION_COUNT -> statQuestionCount(tenantId, workspaceId);
            case QuotaDefaults.KEY_LLM_TOKENS, QuotaDefaults.KEY_EMBEDDING_TOKENS ->
                    statMonthlyTokens(tenantId, workspaceId, quotaKey);
            default -> {
                log.warn("未知配额键，用量记为 0 tenantId={} quotaKey={}", tenantId, quotaKey);
                yield 0L;
            }
        };
        log.debug("配额用量统计 tenantId={} workspaceId={} quotaKey={} used={}", tenantId, workspaceId, quotaKey, used);
        return used;
    }

    /**
     * 配额自查：当前 Workspace 视角九个键的用量与生效上限（PC 端用量页）。
     */
    @Override
    public List<QuotaUsageResponse> listWorkspaceQuotas(Long tenantId, Long workspaceId) {
        List<QuotaUsageResponse> result = new ArrayList<>();
        for (String quotaKey : QuotaDefaults.ALL_KEYS) {
            long used = getCurrentUsage(tenantId, workspaceId, quotaKey);
            long limit = resolveEffectiveLimit(tenantId, workspaceId, quotaKey);
            String period = QuotaDefaults.periodOf(quotaKey);
            Instant resetTime = QuotaDef.PERIOD_MONTHLY.equals(period) ? nextMonthStart() : null;
            result.add(new QuotaUsageResponse(quotaKey, used, limit, period, resetTime));
        }
        log.info("配额自查查询完成 tenantId={} workspaceId={} keys={}", tenantId, workspaceId, QuotaDefaults.ALL_KEYS);
        return result;
    }

    /**
     * 生效上限解析：Workspace 级定义（enabled）优先 → Tenant 总级定义（enabled）→ 内置默认额度。
     * 停用的定义视为"该层级不设限"，继续向上一层解析。
     */
    private long resolveEffectiveLimit(Long tenantId, Long workspaceId, String quotaKey) {
        OptionalLong workspaceLimit = limitAtScope(tenantId, workspaceId, quotaKey);
        if (workspaceLimit.isPresent()) {
            return workspaceLimit.getAsLong();
        }
        OptionalLong tenantLimit = limitAtScope(tenantId, null, quotaKey);
        return tenantLimit.isPresent() ? tenantLimit.getAsLong() : QuotaDefaults.defaultLimit(quotaKey);
    }

    /** 单层级上限：有定义且启用 → 定义上限；有定义但停用 → empty（不设限）；无定义 → 内置默认。 */
    private OptionalLong limitAtScope(Long tenantId, Long scopeWorkspaceId, String quotaKey) {
        QuotaDef def = quotaDefRepository
                .findByTenantIdAndWorkspaceIdAndQuotaKey(tenantId, scopeWorkspaceId, quotaKey)
                .orElse(null);
        if (def == null) {
            return OptionalLong.of(QuotaDefaults.defaultLimit(quotaKey));
        }
        if (!Boolean.TRUE.equals(def.getEnabled())) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(def.getLimitValue());
    }

    // ---------- 用量统计（JdbcTemplate 原生 SQL，显式 tenant_id 过滤） ----------

    private long statWorkspaceCount(Long tenantId) {
        return queryLong(SQL_TEAM_WORKSPACE_COUNT, List.of(tenantId));
    }

    private long statKbCount(Long tenantId, Long workspaceId) {
        return queryLong(SQL_KB_COUNT.replace("%WS%", wsClause(workspaceId)),
                scopedArgs(tenantId, workspaceId));
    }

    private long statProjectCount(Long tenantId, Long workspaceId) {
        return queryLong(SQL_PROJECT_COUNT.replace("%WS%", wsClause(workspaceId)),
                scopedArgs(tenantId, workspaceId));
    }

    private long statDocumentCount(Long tenantId, Long workspaceId) {
        // 双子查询各有一个 tenant 占位与可选 workspace 占位（%WS1%/%WS2% 分别对应 d/kd 别名），参数按出现顺序重复传
        List<Object> args = new ArrayList<>(scopedArgs(tenantId, workspaceId));
        args.addAll(scopedArgs(tenantId, workspaceId));
        return queryLong(SQL_DOCUMENT_COUNT
                .replace("%WS1%", wsClause(workspaceId, "d"))
                .replace("%WS2%", wsClause(workspaceId, "kd")), args);
    }

    private long statChunkCount(Long tenantId, Long workspaceId) {
        List<Object> args = new ArrayList<>(scopedArgs(tenantId, workspaceId));
        args.addAll(scopedArgs(tenantId, workspaceId));
        return queryLong(SQL_CHUNK_COUNT
                .replace("%WS1%", wsClause(workspaceId, "c"))
                .replace("%WS2%", wsClause(workspaceId, "kc")), args);
    }

    private long statStorageBytes(Long tenantId, Long workspaceId) {
        List<Object> args = new ArrayList<>(scopedArgs(tenantId, workspaceId));
        args.addAll(scopedArgs(tenantId, workspaceId));
        return queryLong(SQL_STORAGE_BYTES
                .replace("%WS1%", wsClause(workspaceId, "d"))
                .replace("%WS2%", wsClause(workspaceId, "kd")), args);
    }

    private long statQuestionCount(Long tenantId, Long workspaceId) {
        List<Object> args = new ArrayList<>(scopedArgs(tenantId, workspaceId));
        args.add(Timestamp.from(monthStart()));
        return queryLong(SQL_QUESTION_COUNT.replace("%WS%", wsClause(workspaceId)), args);
    }

    private long statMonthlyTokens(Long tenantId, Long workspaceId, String quotaKey) {
        String tokenType = QuotaDefaults.KEY_EMBEDDING_TOKENS.equals(quotaKey)
                ? QuotaDefaults.TOKEN_TYPE_EMBEDDING
                : QuotaDefaults.TOKEN_TYPE_LLM;
        List<Object> args = new ArrayList<>();
        args.add(tokenType);
        args.addAll(scopedArgs(tenantId, workspaceId));
        args.add(Timestamp.from(monthStart()));
        long used = queryLong(SQL_MONTHLY_TOKENS.replace("%WS%", wsClause(workspaceId)), args);
        log.debug("月度 Token 统计完成 quotaKey={} tokenType={} tenantId={} workspaceId={} monthStart={} used={}",
                quotaKey, tokenType, tenantId, workspaceId, monthStart(), used);
        return used;
    }

    // ---------- SQL 组装辅助 ----------

    /** Workspace 可选过滤子句：null = 租户总口径（无 workspace 条件）。 */
    private static String wsClause(Long workspaceId) {
        return workspaceId == null ? "" : " AND workspace_id = ?";
    }

    /** Workspace 可选过滤子句（带表别名限定）：JOIN 场景下两表均有 workspace_id 列，必须限定避免歧义。 */
    private static String wsClause(Long workspaceId, String qualifier) {
        return workspaceId == null ? "" : " AND " + qualifier + ".workspace_id = ?";
    }

    /** [tenantId, workspaceId?] 参数序列（与 wsClause 占位顺序对应）。 */
    private static List<Object> scopedArgs(Long tenantId, Long workspaceId) {
        return workspaceId == null ? List.of(tenantId) : List.of(tenantId, workspaceId);
    }

    private long queryLong(String sql, List<Object> args) {
        Long value = jdbcTemplate.queryForObject(sql, Long.class, args.toArray());
        return value == null ? 0L : value;
    }

    // ---------- 月度周期 ----------

    /** 自然月起点：当月 1 号 00:00（系统时区，与 TIMESTAMP 落库口径一致）。 */
    private static Instant monthStart() {
        return YearMonth.now().atDay(1).atStartOfDay(ZoneId.systemDefault()).toInstant();
    }

    /** 月度重置时间：下月 1 号 00:00（需求文档 10.6，自然月重置）。 */
    private static Instant nextMonthStart() {
        return YearMonth.now().plusMonths(1).atDay(1).atStartOfDay(ZoneId.systemDefault()).toInstant();
    }
}
