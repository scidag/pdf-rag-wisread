package com.wisread.quota;

import com.wisread.entity.QuotaDef;

import java.util.List;
import java.util.Map;

/**
 * 配额键与内置默认额度常量（SaaS 阶段二，需求文档 10.1）。
 * 九个配额键：存量类（STOCK，删除即释放）+ 月度类（MONTHLY，自然月重置）。
 * quota_defs 无对应记录时使用本类内置默认值兜底；后续套餐管理可通过 quota_defs 覆盖。
 */
public final class QuotaDefaults {

    // ---------- 存量类（STOCK） ----------
    /** 该 Tenant 下 TEAM Workspace 数（删除即释放）。 */
    public static final String KEY_WORKSPACE_COUNT = "workspace_count";
    /** 每 Workspace 的知识库数（软删除即释放）。 */
    public static final String KEY_KB_COUNT = "kb_count";
    /** 每 Workspace 的项目数（软删除即释放）。 */
    public static final String KEY_PROJECT_COUNT = "project_count";
    /** 有效文档数（项目链 + 知识库链合计，软删除即释放）。 */
    public static final String KEY_DOCUMENT_COUNT = "document_count";
    /** 有效向量 Chunk 数（项目链 + 知识库链合计，软删除即释放）。 */
    public static final String KEY_CHUNK_COUNT = "chunk_count";
    /** MinIO 实际占用字节（文件删除即释放）。 */
    public static final String KEY_STORAGE_BYTES = "storage_bytes";

    // ---------- 月度类（MONTHLY，自然月重置） ----------
    /** 问答次数（当月 chat_logs 计数）。 */
    public static final String KEY_QUESTION_COUNT = "question_count";
    /** LLM Token 月度用量（usage_logs token_type=LLM 的 input+output 合计）。 */
    public static final String KEY_LLM_TOKENS = "llm_tokens";
    /** Embedding Token 月度用量（usage_logs token_type=EMBEDDING 的 input+output 合计）。 */
    public static final String KEY_EMBEDDING_TOKENS = "embedding_tokens";

    // ---------- 计量类型（usage_logs.token_type） ----------
    /** 对话/改写等 LLM 调用。 */
    public static final String TOKEN_TYPE_LLM = "LLM";
    /** 向量化调用。 */
    public static final String TOKEN_TYPE_EMBEDDING = "EMBEDDING";

    /** 全部配额键（配额自查页遍历用，按存量→月度排序，顺序稳定）。 */
    public static final List<String> ALL_KEYS = List.of(
            KEY_WORKSPACE_COUNT, KEY_KB_COUNT, KEY_PROJECT_COUNT,
            KEY_DOCUMENT_COUNT, KEY_CHUNK_COUNT, KEY_STORAGE_BYTES,
            KEY_QUESTION_COUNT, KEY_LLM_TOKENS, KEY_EMBEDDING_TOKENS);

    // 内置默认额度（quota_defs 未配置时的兜底，合理设值即可，后续套餐管理可改）
    private static final Map<String, Long> DEFAULT_LIMITS = Map.of(
            KEY_WORKSPACE_COUNT, 5L,
            KEY_KB_COUNT, 20L,
            KEY_PROJECT_COUNT, 50L,
            KEY_DOCUMENT_COUNT, 500L,
            KEY_CHUNK_COUNT, 200_000L,
            KEY_STORAGE_BYTES, 5L * 1024 * 1024 * 1024, // 5GB
            KEY_QUESTION_COUNT, 500L,
            KEY_LLM_TOKENS, 2_000_000L,
            KEY_EMBEDDING_TOKENS, 5_000_000L);

    // 各键默认周期（quota_defs 未配置时按键推断）
    private static final Map<String, String> PERIODS = Map.of(
            KEY_WORKSPACE_COUNT, QuotaDef.PERIOD_STOCK,
            KEY_KB_COUNT, QuotaDef.PERIOD_STOCK,
            KEY_PROJECT_COUNT, QuotaDef.PERIOD_STOCK,
            KEY_DOCUMENT_COUNT, QuotaDef.PERIOD_STOCK,
            KEY_CHUNK_COUNT, QuotaDef.PERIOD_STOCK,
            KEY_STORAGE_BYTES, QuotaDef.PERIOD_STOCK,
            KEY_QUESTION_COUNT, QuotaDef.PERIOD_MONTHLY,
            KEY_LLM_TOKENS, QuotaDef.PERIOD_MONTHLY,
            KEY_EMBEDDING_TOKENS, QuotaDef.PERIOD_MONTHLY);

    // 各键中文名（超限提示与自查页展示用）
    private static final Map<String, String> DISPLAY_NAMES = Map.of(
            KEY_WORKSPACE_COUNT, "团队空间数量",
            KEY_KB_COUNT, "知识库数量",
            KEY_PROJECT_COUNT, "项目数量",
            KEY_DOCUMENT_COUNT, "文档数量",
            KEY_CHUNK_COUNT, "向量分块数量",
            KEY_STORAGE_BYTES, "存储空间",
            KEY_QUESTION_COUNT, "问答次数",
            KEY_LLM_TOKENS, "LLM Token",
            KEY_EMBEDDING_TOKENS, "Embedding Token");

    private QuotaDefaults() {
    }

    /** 内置默认上限；未知键返回 Long.MAX_VALUE（不设限兜底，避免误拦截）。 */
    public static long defaultLimit(String quotaKey) {
        return DEFAULT_LIMITS.getOrDefault(quotaKey, Long.MAX_VALUE);
    }

    /** 键对应的默认周期（STOCK / MONTHLY）。 */
    public static String periodOf(String quotaKey) {
        return PERIODS.getOrDefault(quotaKey, QuotaDef.PERIOD_STOCK);
    }

    /** 键对应的中文名；未知键原样返回键名。 */
    public static String displayName(String quotaKey) {
        return DISPLAY_NAMES.getOrDefault(quotaKey, quotaKey);
    }

    /** 该键是否为月度周期。 */
    public static boolean isMonthly(String quotaKey) {
        return QuotaDef.PERIOD_MONTHLY.equals(periodOf(quotaKey));
    }
}
