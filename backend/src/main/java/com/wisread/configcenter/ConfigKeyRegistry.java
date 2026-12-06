package com.wisread.configcenter;

import com.wisread.exception.ApiException;
import org.springframework.http.HttpStatus;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 配置键注册表（文档 5.1 总表 A1~A19）。
 *
 * <p>每个键声明四要素：
 * <ul>
 *   <li>{@code configKey}：与 V13 迁移种子 platform_config.config_key 一致；</li>
 *   <li>{@code valueType}：LONG / DOUBLE / BOOLEAN / STRING / JSON，写入校验依据；</li>
 *   <li>{@code builtinDefault}：内置兜底默认值（JSON 文本），当平台 default_value 为 NULL 时使用；
 *       A14/A15/A16（Prompt 类）内置兜底为 NULL——业务代码暂回退现有常量，接线时处理；</li>
 *   <li>{@code scope}：覆盖层级（TENANT_ONLY / TENANT_KB / TENANT_KB_PROJECT）。</li>
 * </ul>
 *
 * <p>{@code sensitive} 为 true 的键（A14 回答 Prompt / A15 记忆提取 Prompt / A16 改写 Prompt）
 * 在审计日志中必须脱敏为 "***"，不得明文入库。
 */
public enum ConfigKeyRegistry {

    /** A1 单文件大小上限（字节），1MB ~ 100MB。 */
    A1_UPLOAD_FILE_MAX_BYTES("a1_upload_file_max_bytes", ConfigValueType.LONG, "104857600", ConfigScope.TENANT_ONLY, false),

    /** A2 每项目文档数上限。文档 5.1 层级为 Tenant/Project，三值枚举下并入 KB（KB 级覆盖对其无业务意义）。 */
    A2_PROJECT_DOCUMENT_LIMIT("a2_project_document_limit", ConfigValueType.LONG, "5", ConfigScope.TENANT_KB_PROJECT, false),

    /** A3 单文档 Token 上限，10000 ~ 500000。 */
    A3_DOCUMENT_TOKEN_LIMIT("a3_document_token_limit", ConfigValueType.LONG, "500000", ConfigScope.TENANT_ONLY, false),

    /** A4 失败自动重试次数，0 ~ 5。 */
    A4_AUTO_RETRY_LIMIT("a4_auto_retry_limit", ConfigValueType.LONG, "2", ConfigScope.TENANT_ONLY, false),

    /** A5 分块与解析参数。 */
    A5_CHUNKING_PARAMS("a5_chunking_params", ConfigValueType.JSON,
            "{\"minChars\":300,\"maxChars\":512,\"overlap\":80,\"targetTokens\":350,\"maxUnits\":120}",
            ConfigScope.TENANT_KB_PROJECT, false),

    /** A6 检索 topK，1 ~ 50。 */
    A6_RETRIEVAL_TOP_K("a6_retrieval_top_k", ConfigValueType.LONG, "10", ConfigScope.TENANT_KB_PROJECT, false),

    /** A7 相似度阈值（越大越严格），0 ~ 1。 */
    A7_SIMILARITY_THRESHOLD("a7_similarity_threshold", ConfigValueType.DOUBLE, "0.65", ConfigScope.TENANT_KB_PROJECT, false),

    /** A8 Rerank 开关与截断数（topN 1 ~ 20）。 */
    A8_RERANK_PARAMS("a8_rerank_params", ConfigValueType.JSON,
            "{\"enabled\":true,\"topN\":3}",
            ConfigScope.TENANT_KB_PROJECT, false),

    /** A9 Agentic RAG 开关与参数。 */
    A9_AGENTIC_PARAMS("a9_agentic_params", ConfigValueType.JSON,
            "{\"enabled\":true,\"maxRounds\":2,\"budgetMs\":8000,\"concurrency\":8,\"fallbackTopK\":10}",
            ConfigScope.TENANT_KB, false),

    /** A10 检索充分性评估阈值。 */
    A10_SUFFICIENCY_PARAMS("a10_sufficiency_params", ConfigValueType.JSON,
            "{\"lowHitsMin\":3,\"weakTopMargin\":0.05,\"weakTopAbsolute\":0.5}",
            ConfigScope.TENANT_KB, false),

    /** A11 用户长期记忆参数。 */
    A11_MEMORY_PARAMS("a11_memory_params", ConfigValueType.JSON,
            "{\"enabled\":true,\"injectTopK\":3,\"injectMinSimilarity\":0.55,\"dedupSimilarity\":0.92,"
                    + "\"maxMemoriesPerUser\":200,\"extractEnabled\":true}",
            ConfigScope.TENANT_ONLY, false),

    /** A12 Chat 模型与温度（模型须在 model_registry 白名单内；temperature 0 ~ 2）。 */
    A12_CHAT_MODEL("a12_chat_model", ConfigValueType.JSON,
            "{\"model\":\"qwen3.7-max-2026-06-08\",\"temperature\":0.7}",
            ConfigScope.TENANT_KB, false),

    /** A13 Embedding 模型与维度（切换需影子重建索引）。 */
    A13_EMBEDDING_MODEL("a13_embedding_model", ConfigValueType.JSON,
            "{\"model\":\"qwen3.7-text-embedding-flash\",\"dimensions\":1024}",
            ConfigScope.TENANT_KB, false),

    /** A14 回答 System Prompt 与拒答文案（敏感）。内置兜底 NULL = 业务回退现有常量。 */
    A14_ANSWER_PROMPT("a14_answer_prompt", ConfigValueType.JSON, null, ConfigScope.TENANT_KB, true),

    /** A15 记忆提取 Prompt 与触发参数（敏感）。内置兜底 NULL = 业务回退现有常量。 */
    A15_MEMORY_EXTRACT_PARAMS("a15_memory_extract_params", ConfigValueType.JSON, null, ConfigScope.TENANT_ONLY, true),

    /** A16 查询改写 Prompt（敏感）。内置兜底 NULL = 业务回退现有常量。 */
    A16_REWRITE_PROMPT("a16_rewrite_prompt", ConfigValueType.JSON, null, ConfigScope.TENANT_KB, true),

    /** A17 引用片段长度，40 ~ 500。 */
    A17_CITATION_SNIPPET_LENGTH("a17_citation_snippet_length", ConfigValueType.LONG, "120", ConfigScope.TENANT_KB, false),

    /** A18 上传文件类型白名单（租户只能取平台允许类型的子集）。 */
    A18_UPLOAD_FILE_TYPES("a18_upload_file_types", ConfigValueType.JSON,
            "[\"pdf\",\"docx\",\"xlsx\",\"txt\",\"md\"]",
            ConfigScope.TENANT_ONLY, false),

    /** A19 Embedding 批量大小（平台为主，租户只读或受限）。 */
    A19_EMBEDDING_BATCH_SIZE("a19_embedding_batch_size", ConfigValueType.LONG, "20", ConfigScope.TENANT_ONLY, false);

    private static final Map<String, ConfigKeyRegistry> BY_KEY = new HashMap<>();

    static {
        for (ConfigKeyRegistry item : values()) {
            BY_KEY.put(item.configKey, item);
        }
    }

    private final String configKey;
    private final ConfigValueType valueType;
    /** 内置兜底默认值（JSON 文本）；与 V13 种子 default_value 一致，NULL 表示业务回退现有常量。 */
    private final String builtinDefault;
    private final ConfigScope scope;
    private final boolean sensitive;

    ConfigKeyRegistry(String configKey, ConfigValueType valueType, String builtinDefault,
                      ConfigScope scope, boolean sensitive) {
        this.configKey = configKey;
        this.valueType = valueType;
        this.builtinDefault = builtinDefault;
        this.scope = scope;
        this.sensitive = sensitive;
    }

    public String configKey() {
        return configKey;
    }

    public ConfigValueType valueType() {
        return valueType;
    }

    /** 内置兜底默认值（JSON 文本，可能为 null）。 */
    public String builtinDefault() {
        return builtinDefault;
    }

    /** 覆盖层级。 */
    public ConfigScope scope() {
        return scope;
    }

    /** 是否敏感（Prompt 类），审计日志须脱敏。 */
    public boolean sensitive() {
        return sensitive;
    }

    /** 按 configKey 查找，未知键返回 empty。 */
    public static Optional<ConfigKeyRegistry> fromKey(String configKey) {
        if (configKey == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(BY_KEY.get(configKey));
    }

    /** 按 configKey 查找，未知键抛 400。 */
    public static ConfigKeyRegistry require(String configKey) {
        return fromKey(configKey).orElseThrow(() ->
                new ApiException(HttpStatus.BAD_REQUEST, "未知配置键: " + configKey));
    }
}
