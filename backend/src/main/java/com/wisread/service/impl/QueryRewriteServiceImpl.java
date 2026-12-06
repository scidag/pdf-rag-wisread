package com.wisread.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.wisread.configcenter.ConfigScope;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.model.RetryRewriteResult;
import com.wisread.quota.QuotaDefaults;
import com.wisread.quota.QuotaService;
import com.wisread.quota.UsageRecord;
import com.wisread.security.TraceIdFilter;
import com.wisread.service.QueryRewriteService;
import com.wisread.service.TokenCounter;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 问题改写服务实现（QueryRewriteServiceImpl）。
 *
 * <p>实现要点：
 * <ul>
 *   <li>无历史则直接返回原问题——首轮对话无需改写，也省一次 LLM 调用。</li>
 *   <li>有历史时，把历史对话（role: content）拼接后连同当前问题发给 LLM，
 *       要求只输出改写后的独立问题；若 LLM 返回为空，则回退使用原问题，保证检索流程不中断。</li>
 *   <li>改写 Prompt 从配置中心 a16_rewrite_prompt 读取（KB 级覆盖优先，其次租户级），
 *       配置缺失/字段缺失/读取失败回退内置默认常量（a16 注册表内置兜底为 NULL，常量回退在本处）。
 *       是否跳过改写的现有逻辑（无指代词跳过）保留不变。</li>
 *   <li>计量：改写完成的 LLM Token 经 QuotaService.recordUsage 记入 usage_logs
 *       （tokenType=LLM，requestId=traceId），查询改写计入 LLM 用量口径。</li>
 * </ul>
 */
@Service
public class QueryRewriteServiceImpl implements QueryRewriteService {

    private static final Logger log = LoggerFactory.getLogger(QueryRewriteServiceImpl.class);

    /** a16_rewrite_prompt 配置键（V13 种子，TENANT/KB 层级，默认 NULL = 内置兜底）。 */
    private static final String KEY_A16_REWRITE_PROMPT = "a16_rewrite_prompt";

    /**
     * 改写提示词（A16 内置兜底；配置缺失/字段缺失/读取失败时回退）。
     */
    private static final String DEFAULT_REWRITE_PROMPT =
            "根据历史对话，把用户当前问题改写为独立完整的问题，只输出改写后的问题。";

    private final ChatModel chatModel;
    private final TokenCounter tokenCounter;
    private final QuotaService quotaService;
    private final ConfigService configService;
    private final String chatModelName;
    @org.springframework.beans.factory.annotation.Value("${wisread.rewrite.skip-without-pronoun:true}")
    private boolean skipWithoutPronoun;

    public QueryRewriteServiceImpl(
            ChatModel chatModel,
            TokenCounter tokenCounter,
            QuotaService quotaService,
            ConfigService configService,
            @Value("${spring.ai.dashscope.chat.options.model:qwen3.7-plus}") String chatModelName
    ) {
        this.chatModel = chatModel;
        this.tokenCounter = tokenCounter;
        this.quotaService = quotaService;
        this.configService = configService;
        this.chatModelName = chatModelName;
    }

    /**
     * 改写用户问题。
     *
     * <p>做什么：无历史直接返回原问题；有历史则调 LLM 将其改写为独立问题。
     * 为什么：仅多轮对话才需要结合上下文补全指代，首轮改写无收益且浪费调用。
     */
    public String rewrite(String question, List<com.wisread.entity.Message> history, Long userId) {
        return rewrite(question, history, userId, null, null, null);
    }

    /**
     * 改写用户问题（带租户/空间/KB 归属，用于 A16 配置分层与配额计量归属）。
     */
    public String rewrite(String question, List<com.wisread.entity.Message> history, Long userId,
                          Long tenantId, Long workspaceId, Long knowledgeBaseId) {
        // 无历史则无需改写，原样返回，避免无意义 LLM 调用
        if (history.isEmpty()) {
            return question;
        }
        // 无指代且不是过短问题时跳过改写，减少无效 LLM 调用
        if (skipWithoutPronoun && !containsPronoun(question)) {
            if (log.isDebugEnabled()) {
                log.debug("查询改写跳过（无指代词） userId={}", userId);
            }
            return question;
        }
        // A16 改写 Prompt：KB 级覆盖优先，其次租户级，缺省回退内置常量
        String rewritePrompt = resolveRewritePrompt(tenantId, workspaceId, knowledgeBaseId);
        // 将历史消息拼成 "role: content" 文本，作为上下文
        String historyText = history.stream()
                .map(message -> message.getRole() + ": " + message.getContent())
                .collect(Collectors.joining("\n"));
        SystemMessage system = new SystemMessage(rewritePrompt);
        // 组装输入：历史 + 当前问题
        String inputText = "历史对话：\n" + historyText + "\n\n当前问题：" + question;
        UserMessage user = new UserMessage(inputText);
        // 调用大模型生成改写结果
        ChatResponse response = chatModel.call(new Prompt(List.of(system, user)));
        String rewritten = response.getResult().getOutput().getText();
        // 记录本次改写消耗的 token：优先取 usage 元数据，缺失回退 tokenCounter 估算（输入 + 输出）
        ChatResponseMetadata metadata = response.getMetadata();
        Usage usage = metadata != null ? metadata.getUsage() : null;
        int inputTokens = usage != null && usage.getPromptTokens() != null
                ? usage.getPromptTokens()
                : tokenCounter.count(rewritePrompt) + tokenCounter.count(inputText);
        int outputTokens = usage != null && usage.getCompletionTokens() != null
                ? usage.getCompletionTokens()
                : tokenCounter.count(rewritten == null ? "" : rewritten);
        recordLlmUsage(userId, tenantId, workspaceId, knowledgeBaseId, metadata, inputTokens, outputTokens);
        // LLM 返回为空时回退到原问题，保证检索流程不中断
        return rewritten == null || rewritten.isBlank() ? question : rewritten.trim();
    }

    private boolean containsPronoun(String question) {
        return question.matches(".*(它|他|她|这个|那个|这些|那些|上述|上面|以上).*");
    }

    // ------------------------------------------------------------------
    // A16 改写 Prompt（a16_rewrite_prompt，TENANT/KB 层级）
    // ------------------------------------------------------------------

    /**
     * 解析 A16 改写 Prompt：KB 级覆盖优先，其次租户级，字段缺失/读取失败回退内置常量。
     * 上下文缺失时走 TenantContext 兜底（rewriteForRetry 路径未传租户参数）。
     */
    private String resolveRewritePrompt(Long tenantId, Long workspaceId, Long knowledgeBaseId) {
        Long effectiveTenantId = tenantId != null ? tenantId : TenantContext.getTenantId();
        if (effectiveTenantId == null) {
            log.debug("查询改写无租户上下文，A16 使用内置默认 Prompt");
            return DEFAULT_REWRITE_PROMPT;
        }
        try {
            JsonNode a16 = knowledgeBaseId != null
                    ? configService.getJson(effectiveTenantId, workspaceId, ConfigScope.RESOURCE_TYPE_KB,
                            knowledgeBaseId, KEY_A16_REWRITE_PROMPT)
                    : configService.getJson(effectiveTenantId, workspaceId, null, null, KEY_A16_REWRITE_PROMPT);
            if (a16 != null && a16.path("systemPrompt").isTextual()
                    && !a16.path("systemPrompt").asText().isBlank()) {
                return a16.path("systemPrompt").asText();
            }
        } catch (Exception exception) {
            log.warn("读取 A16 改写 Prompt 失败，回退内置默认 tenantId={} knowledgeBaseId={}",
                    effectiveTenantId, knowledgeBaseId, exception);
        }
        return DEFAULT_REWRITE_PROMPT;
    }

    // ------------------------------------------------------------------
    // 配额计量（SaaS 阶段二，需求文档 10.4：查询改写计入 LLM 用量）
    // ------------------------------------------------------------------

    /**
     * 配额计量（tokenType=LLM）。模型名优先取 ChatResponse 元数据，缺失回退 yml 默认。
     * 归属：TenantContext 优先（异步链路已复制），缺失回落调用方参数；
     * recordUsage 内部已吞异常（只 WARN），不影响改写主流程。
     */
    private void recordLlmUsage(Long userId, Long tenantId, Long workspaceId, Long knowledgeBaseId,
                                ChatResponseMetadata metadata, int inputTokens, int outputTokens) {
        String model = metadata != null && metadata.getModel() != null
                ? metadata.getModel() : chatModelName;
        TenantContext.WorkspaceContext context = TenantContext.get();
        // 归属优先取请求上下文（异步线程经 TaskDecorator 复制）；上下文缺失回落调用方参数，可空
        Long usageTenantId = context != null ? Long.valueOf(context.tenantId()) : tenantId;
        Long usageWorkspaceId = context != null ? Long.valueOf(context.workspaceId()) : workspaceId;
        quotaService.recordUsage(new UsageRecord(
                userId,
                usageTenantId,
                usageWorkspaceId,
                knowledgeBaseId,
                null,
                MDC.get(TraceIdFilter.TRACE_ID_KEY),
                QuotaDefaults.TOKEN_TYPE_LLM,
                model,
                inputTokens,
                outputTokens
        ));
    }

    /**
     * 补检索改写（Agentic RAG 阶段 1，spec 4.2.5）。
     *
     * <p>做什么：对首轮改写后的独立问题换一个检索角度再生成一个检索表达。
     * 为什么：首轮命中不足时，换检索角度可能召回新候选；结果用状态机表达，
     * 失败/无效绝不回退原问题重查（相同查询只是重复付费）。
     * 注意：本方法的 Prompt 是补检索专用提示词（语义与 A16 改写不同），保持内置常量不走 A16 配置。
     */
    @Override
    public RetryRewriteResult rewriteForRetry(String question, Long userId) {
        SystemMessage system = new SystemMessage(
                "针对下面的问题换一个检索角度生成检索词。"
                        + "必须保留原问题的关键实体、时间范围、版本号与限定条件，"
                        + "不得改变原问题的语义目标，只换检索角度。"
                        + "只输出一个检索表达，不回答问题。"
        );
        UserMessage user = new UserMessage(question);
        ChatResponse response;
        try {
            response = chatModel.call(new Prompt(List.of(system, user)));
        } catch (Exception e) {
            // LLM 调用未完成：不计量，直接结束补检（PASSTHROUGH）
            log.error("补检改写 LLM 调用失败 userId={}", userId, e);
            return RetryRewriteResult.of(RetryRewriteResult.Type.PASSTHROUGH);
        }
        String output = response.getResult().getOutput().getText();
        // 调用已完成即计量（含结果判 INVALID 的场景），与 rewrite() 同一模式
        ChatResponseMetadata metadata = response.getMetadata();
        Usage usage = metadata != null ? metadata.getUsage() : null;
        int inputTokens = usage != null && usage.getPromptTokens() != null
                ? usage.getPromptTokens()
                : tokenCounter.count(question);
        int outputTokens = usage != null && usage.getCompletionTokens() != null
                ? usage.getCompletionTokens()
                : tokenCounter.count(output == null ? "" : output);
        recordLlmUsage(userId, null, null, null, metadata, inputTokens, outputTokens);
        String trimmed = output == null ? null : output.trim();
        if (trimmed == null || trimmed.isEmpty() || trimmed.equals(question)) {
            // 无效输出：调用已计量，但不再执行无意义的相同检索
            log.info("补检改写结果无效，结束补检 userId={} type=INVALID", userId);
            return RetryRewriteResult.of(RetryRewriteResult.Type.INVALID);
        }
        if (log.isDebugEnabled()) {
            log.debug("补检改写完成 userId={} before={} after={}", userId, question, trimmed);
        }
        return RetryRewriteResult.rewritten(trimmed);
    }
}
