package com.wisread.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.quota.QuotaDefaults;
import com.wisread.quota.QuotaService;
import com.wisread.quota.UsageRecord;
import com.wisread.security.TraceIdFilter;
import com.wisread.service.TokenCounter;
import com.wisread.service.UserMemoryExtractionService;
import com.wisread.service.UserMemoryService;
import com.wisread.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;

/**
 * 长期记忆提取服务实现（尽力而为的旁路任务）。
 *
 * <p>实现要点：
 * <ul>
 *   <li>前置规则过滤（零成本）：内容过短、命中敏感黑名单、无记忆意图词的轮次直接跳过，
 *       拦掉大多数无价值轮次，避免每轮都调 LLM。触发参数（长度阈值）从配置中心
 *       a15_memory_extract_params（TENANT 层级）读取，字段缺失回退内置默认常量。</li>
 *   <li>LLM 提取：提取 Prompt 同样读 a15（systemPrompt 字段），缺省回退内置默认 Prompt；
 *       要求输出 JSON 数组（content/category/importance），解析失败回退为不保存。</li>
 *   <li>提取开关（a11 extractEnabled）由调用方与 yml 发版级保险丝取 AND 后传入，
 *       开关关闭或线程池饱和时直接跳过。</li>
 *   <li>全程吞异常记 warn：记忆是热上下文之外的旁路能力，任何失败不得影响问答主流程。</li>
 *   <li>计量：提取调用的 LLM Token 经 QuotaService.recordUsage 记入 usage_logs
 *       （tokenType=LLM，requestId=traceId），写入失败由配额引擎内部告警，不拖累主流程。</li>
 * </ul>
 */
@Service
public class UserMemoryExtractionServiceImpl implements UserMemoryExtractionService {

    private static final Logger log = LoggerFactory.getLogger(UserMemoryExtractionServiceImpl.class);

    /** a15_memory_extract_params 配置键（V13 种子，TENANT 层级，默认 NULL = 内置兜底）。 */
    private static final String KEY_A15_MEMORY_EXTRACT_PARAMS = "a15_memory_extract_params";

    // 敏感信息黑名单：命中即不入库（防密码/密钥/证件等被沉淀进记忆）
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)(密码|口令|passwd|password|secret|token|api[_-]?key|密钥|身份证|银行卡|credit card)");
    // 意图词：用户消息包含其一才值得调 LLM 提取
    private static final Pattern INTENT = Pattern.compile(
            "(记住|我是|我的|我们公司|我在|我喜欢|我习惯|我偏好|我叫|以后|我职业|我的工作)");
    /**
     * 提取提示词（A15 内置兜底，配置缺失/字段缺失时回退；平台安全规则随 Prompt 内置不可被租户覆盖）。
     */
    private static final String DEFAULT_EXTRACT_SYSTEM_PROMPT = """
            你是记忆提取器。从下面这轮问答中提取值得长期记住的用户信息（身份、技术背景、偏好、目标、约束），
            输出 JSON 数组，每条格式：{"content": "...", "category": "FACT|GOAL|CONTEXT", "importance": 1-5}。
            规则：
            - 只提取关于"用户"的信息，不提取文档内容本身
            - 每条必须独立完整、脱离上下文仍可理解，不超过 50 字
            - 没有可提取内容时输出 []
            只输出 JSON，不要输出任何其他文字。
            """;

    // A15 触发参数内置兜底（配置缺失/字段缺失时回退；与原常量一致）
    /** 内容短于该长度的轮次基本不含可沉淀信息，直接跳过 */
    private static final int DEFAULT_MIN_QUESTION_LENGTH = 30;
    /** 送入 LLM 的回答截断上限，控制提取调用的 token 成本 */
    private static final int DEFAULT_MAX_ANSWER_LENGTH = 2000;
    /** 单条记忆内容截断上限 */
    private static final int DEFAULT_MAX_MEMORY_CONTENT_LENGTH = 200;

    /**
     * A15 生效参数（processAsk 一次解析全程复用）。
     *
     * @param systemPrompt           提取提示词
     * @param minQuestionLength      触发提取的最短提问长度
     * @param maxAnswerLength        送入 LLM 的回答截断上限
     * @param maxMemoryContentLength 单条记忆内容截断上限
     */
    private record ExtractionParams(String systemPrompt, int minQuestionLength,
                                    int maxAnswerLength, int maxMemoryContentLength) {
    }

    private final ChatModel chatModel;
    private final TokenCounter tokenCounter;
    private final QuotaService quotaService;
    private final UserMemoryService userMemoryService;
    private final ConfigService configService;
    private final ObjectMapper objectMapper;
    private final Executor executor;
    private final String chatModelName;

    public UserMemoryExtractionServiceImpl(
            ChatModel chatModel,
            TokenCounter tokenCounter,
            QuotaService quotaService,
            UserMemoryService userMemoryService,
            ConfigService configService,
            ObjectMapper objectMapper,
            @Qualifier("chatTaskExecutor") Executor executor,
            @Value("${spring.ai.dashscope.chat.options.model:qwen3.7-plus}") String chatModelName
    ) {
        this.chatModel = chatModel;
        this.tokenCounter = tokenCounter;
        this.quotaService = quotaService;
        this.userMemoryService = userMemoryService;
        this.configService = configService;
        this.objectMapper = objectMapper;
        this.executor = executor;
        this.chatModelName = chatModelName;
    }

    /**
     * 异步提取入口：复用 chatTaskExecutor，线程池饱和时直接丢弃本次提取（尽力而为）。
     *
     * @param extractEnabled 提取开关（调用方已将 yml 发版级保险丝与 A11 extractEnabled 取 AND）
     */
    public void extractAsync(Long userId, Long conversationId, String userMessage, String assistantMessage,
                             boolean extractEnabled) {
        if (!extractEnabled) {
            return;
        }
        try {
            executor.execute(() -> extract(userId, conversationId, userMessage, assistantMessage));
        } catch (RejectedExecutionException exception) {
            log.warn("user memory extraction rejected conversationId={}", conversationId);
        }
    }

    /**
     * 同步提取流程（包级可见，便于单测）：解析 A15 参数 → 过滤 → LLM 提取 → 解析入库。
     */
    void extract(Long userId, Long conversationId, String userMessage, String assistantMessage) {
        try {
            ExtractionParams params = resolveExtractionParams();
            if (!shouldExtract(userMessage, params.minQuestionLength())) {
                return;
            }
            List<Map<String, Object>> items = callExtractionModel(userId, userMessage, assistantMessage, params);
            for (Map<String, Object> item : items) {
                saveItem(userId, conversationId, item, params.maxMemoryContentLength());
            }
        } catch (Exception exception) {
            log.warn("user memory extraction failed conversationId={}", conversationId, exception);
        }
    }

    // ------------------------------------------------------------------
    // A15 提取参数与 Prompt（a15_memory_extract_params，TENANT 层级）
    // ------------------------------------------------------------------

    /**
     * 解析 A15 生效参数：配置缺失/字段缺失/读取失败回退内置默认常量。
     * a15 注册表内置兜底为 NULL（敏感 Prompt 不入库），常量回退在本处完成。
     */
    private ExtractionParams resolveExtractionParams() {
        Long tenantId = TenantContext.getTenantId();
        String systemPrompt = DEFAULT_EXTRACT_SYSTEM_PROMPT;
        int minQuestionLength = DEFAULT_MIN_QUESTION_LENGTH;
        int maxAnswerLength = DEFAULT_MAX_ANSWER_LENGTH;
        int maxMemoryContentLength = DEFAULT_MAX_MEMORY_CONTENT_LENGTH;
        if (tenantId == null) {
            log.debug("记忆提取无 TenantContext，A15 使用内置默认参数");
            return new ExtractionParams(systemPrompt, minQuestionLength, maxAnswerLength, maxMemoryContentLength);
        }
        try {
            JsonNode a15 = configService.getJson(tenantId, KEY_A15_MEMORY_EXTRACT_PARAMS);
            if (a15 != null) {
                if (a15.path("systemPrompt").isTextual() && !a15.path("systemPrompt").asText().isBlank()) {
                    systemPrompt = a15.path("systemPrompt").asText();
                }
                if (a15.path("minQuestionLength").isNumber()) {
                    minQuestionLength = Math.max(1, a15.path("minQuestionLength").asInt());
                }
                if (a15.path("maxAnswerLength").isNumber()) {
                    maxAnswerLength = Math.max(100, a15.path("maxAnswerLength").asInt());
                }
                if (a15.path("maxMemoryContentLength").isNumber()) {
                    maxMemoryContentLength = Math.max(50, a15.path("maxMemoryContentLength").asInt());
                }
            }
            if (log.isDebugEnabled()) {
                log.debug("A15 提取参数生效 tenantId={} customPrompt={} minQuestionLength={} maxAnswerLength={} maxMemoryContentLength={}",
                        tenantId, systemPrompt != DEFAULT_EXTRACT_SYSTEM_PROMPT,
                        minQuestionLength, maxAnswerLength, maxMemoryContentLength);
            }
        } catch (Exception exception) {
            log.warn("读取 A15 记忆提取参数失败，回退内置默认 tenantId={}", tenantId, exception);
        }
        return new ExtractionParams(systemPrompt, minQuestionLength, maxAnswerLength, maxMemoryContentLength);
    }

    /**
     * 前置规则过滤：过短、敏感、无意图词的轮次不值得提取。
     */
    private boolean shouldExtract(String userMessage, int minQuestionLength) {
        if (userMessage == null || userMessage.length() < minQuestionLength) {
            return false;
        }
        if (SENSITIVE.matcher(userMessage).find()) {
            return false;
        }
        return INTENT.matcher(userMessage).find();
    }

    /**
     * 调 LLM 提取记忆，解析 JSON 数组；token 数优先取 ChatResponse usage 元数据，
     * 缺失时回退 tokenCounter 估算，经 recordUsage 记入配额计量（tokenType=LLM）。
     */
    private List<Map<String, Object>> callExtractionModel(
            Long userId, String userMessage, String assistantMessage, ExtractionParams params
    ) {
        String answer = truncate(assistantMessage == null ? "" : assistantMessage, params.maxAnswerLength());
        String inputText = "用户提问：\n" + userMessage + "\n\n助手回答：\n" + answer;
        ChatResponse response = chatModel.call(new Prompt(List.of(
                new SystemMessage(params.systemPrompt()),
                new UserMessage(inputText))));
        String raw = response.getResult().getOutput().getText();
        ChatResponseMetadata metadata = response.getMetadata();
        Usage usage = metadata != null ? metadata.getUsage() : null;
        // usage 元数据缺失时回退本地估算（口径：Prompt 全文 + 输出文本逐 token 计数）
        int inputTokens = usage != null && usage.getPromptTokens() != null
                ? usage.getPromptTokens()
                : tokenCounter.count(params.systemPrompt()) + tokenCounter.count(inputText);
        int outputTokens = usage != null && usage.getCompletionTokens() != null
                ? usage.getCompletionTokens()
                : tokenCounter.count(raw == null ? "" : raw);
        recordLlmUsage(userId, inputTokens, outputTokens);
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return parseItems(stripCodeFence(raw.trim()));
    }

    /**
     * 配额计量（tokenType=LLM）：归属从 TenantContext 取（异步线程由 TaskDecorator 复制，
     * 缺失时留空由配额引擎兜底）；recordUsage 内部已吞异常，不影响提取主流程。
     */
    private void recordLlmUsage(Long userId, int inputTokens, int outputTokens) {
        TenantContext.WorkspaceContext context = TenantContext.get();
        quotaService.recordUsage(new UsageRecord(
                userId,
                context == null ? null : context.tenantId(),
                context == null ? null : context.workspaceId(),
                null,
                null,
                MDC.get(TraceIdFilter.TRACE_ID_KEY),
                QuotaDefaults.TOKEN_TYPE_LLM,
                chatModelName,
                inputTokens,
                outputTokens
        ));
    }

    /**
     * 解析 LLM 输出的 JSON 数组，格式异常时返回空列表（不保存任何条目）。
     */
    private List<Map<String, Object>> parseItems(String json) {
        try {
            List<Map<String, Object>> items =
                    objectMapper.readValue(json, new TypeReference<List<Map<String, Object>>>() { });
            return items == null ? List.of() : items;
        } catch (Exception exception) {
            log.warn("user memory extraction returned non-JSON output");
            return List.of();
        }
    }

    /**
     * 单条记忆入库：字段校验与归一化（category/importance 非法值回退默认）。
     */
    private void saveItem(Long userId, Long conversationId, Map<String, Object> item, int maxMemoryContentLength) {
        Object rawContent = item.get("content");
        if (rawContent == null) {
            return;
        }
        String content = truncate(String.valueOf(rawContent).trim(), maxMemoryContentLength);
        if (content.isEmpty() || SENSITIVE.matcher(content).find()) {
            return;
        }
        userMemoryService.save(userId, content, normalizeCategory(item.get("category")),
                normalizeImportance(item.get("importance")), conversationId);
    }

    /**
     * category 合法值：FACT / GOAL / CONTEXT，其余回退 FACT。
     */
    private String normalizeCategory(Object category) {
        String value = category == null ? "" : String.valueOf(category).trim().toUpperCase();
        return switch (value) {
            case "GOAL", "CONTEXT" -> value;
            default -> "FACT";
        };
    }

    /**
     * importance 合法值：1-5，其余回退 3。
     */
    private int normalizeImportance(Object importance) {
        try {
            int value = Integer.parseInt(String.valueOf(importance).trim());
            return Math.min(5, Math.max(1, value));
        } catch (NumberFormatException exception) {
            return 3;
        }
    }

    /**
     * 剥掉 LLM 可能包裹的 ```json 代码围栏。
     */
    private String stripCodeFence(String raw) {
        if (raw.startsWith("```")) {
            int firstNewline = raw.indexOf('\n');
            int lastFence = raw.lastIndexOf("```");
            if (firstNewline > 0 && lastFence > firstNewline) {
                return raw.substring(firstNewline + 1, lastFence).trim();
            }
        }
        return raw;
    }

    private String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
