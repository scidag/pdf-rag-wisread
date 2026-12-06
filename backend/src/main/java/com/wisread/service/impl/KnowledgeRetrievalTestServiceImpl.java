package com.wisread.service.impl;

import com.wisread.dto.KnowledgeRetrievalTestRequest;
import com.wisread.dto.KnowledgeRetrievalTestResponse;
import com.wisread.dto.SourceResponse;
import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.ConfigScope;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.entity.KnowledgeBase;
import com.wisread.exception.ApiException;
import com.wisread.model.ChunkSearchResult;
import com.wisread.model.RetrievalIteration;
import com.wisread.model.RetrievalOutcome;
import com.wisread.service.CitationParsingService;
import com.wisread.service.EmbeddingService;
import com.wisread.service.KnowledgeBaseService;
import com.wisread.service.KnowledgeRagOrchestrator;
import com.wisread.service.KnowledgeRetrievalTestService;
import com.wisread.service.QueryRewriteService;
import com.wisread.tenant.TenantContext;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 知识库检索测试服务实现（KnowledgeRetrievalTestServiceImpl）。
 *
 * <p>做什么：按"改写 → 召回 → 重排 → 生成答案"编排一次 RAG 全链路演练：
 * <ol>
 *   <li>归属校验：仅知识库所有者可测（findOwnedKnowledgeBase，越权 403）；</li>
 *   <li>改写：复用现有 QueryRewriteService（无历史时其内部直接透传原问题，标注 passthrough）；</li>
 *   <li>召回：query embedding 后经 {@link KnowledgeRagOrchestrator} 编排检索
 *       （agent 关闭时透传单轮结果），口径统一走 KnowledgeRetrievalPipeline，
 *       与 Chat 绑库问答严格一致；</li>
 *   <li>重排：当前为占位实现（不接重排模型，仅距离排序 + 截断），响应中明确标注；</li>
 *   <li>答案：复用与问答链路同一 ChatModel 生成带编号引用的答案，
 *       引用经 CitationParsingService 校验；命中为空/全部低于阈值时拒答，不调用答案生成。</li>
 * </ol>
 * 为什么：让用户在不发起真实会话的情况下，预览某问题在当前检索配置下的召回与回答效果。
 *
 * <p>SaaS 阶段二接线：展示的生效口径（topK/阈值/rerank）经
 * {@link KnowledgeRetrievalPipeline#loadParams} 从配置中心（A6/A7/A8）读取，
 * 与编排器实际检索口径同源；召回明细摘要长度接 A17（KB 级覆盖）。
 */
@Service
public class KnowledgeRetrievalTestServiceImpl implements KnowledgeRetrievalTestService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeRetrievalTestServiceImpl.class);

    // 拒答文案（命中为空/全部超阈值时返回，不调用答案生成）
    private static final String REJECTION_ANSWER = "未在知识库中找到与问题相关的内容";
    // rerank 占位说明：开启时
    private static final String RERANK_PLACEHOLDER_NOTE = "当前为距离排序占位，未接重排模型";
    // rerank 占位说明：未开启时
    private static final String RERANK_DISABLED_NOTE = "未启用重排，按向量距离升序返回";
    // 检索口径 A6/A7/A8 配置读取失败时，loadParams 的最终回退默认值（与内置默认一致）
    private static final int FALLBACK_TOP_K = 10;
    // A17 配置读取失败时的兜底摘要长度
    private static final int DEFAULT_SNIPPET_LENGTH = 120;

    private final KnowledgeBaseService knowledgeBaseService;
    private final KnowledgeRagOrchestrator knowledgeRagOrchestrator;
    private final EmbeddingService embeddingService;
    private final QueryRewriteService queryRewriteService;
    private final CitationParsingService citationParsingService;
    private final ChatModel chatModel;
    private final ConfigService configService;

    public KnowledgeRetrievalTestServiceImpl(
            KnowledgeBaseService knowledgeBaseService,
            KnowledgeRagOrchestrator knowledgeRagOrchestrator,
            EmbeddingService embeddingService,
            QueryRewriteService queryRewriteService,
            CitationParsingService citationParsingService,
            ChatModel chatModel,
            ConfigService configService
    ) {
        this.knowledgeBaseService = knowledgeBaseService;
        this.knowledgeRagOrchestrator = knowledgeRagOrchestrator;
        this.embeddingService = embeddingService;
        this.queryRewriteService = queryRewriteService;
        this.citationParsingService = citationParsingService;
        this.chatModel = chatModel;
        this.configService = configService;
    }

    /**
     * 执行一次检索测试，分阶段记录结果与耗时。
     */
    @Override
    public KnowledgeRetrievalTestResponse test(
            Long userId,
            Long knowledgeBaseId,
            KnowledgeRetrievalTestRequest request
    ) {
        String question = request.question() == null ? "" : request.question().trim();
        if (question.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "问题不能为空");
        }
        // 归属校验先行：越权/不存在直接 403，不做任何检索与生成
        KnowledgeBase knowledgeBase = knowledgeBaseService.findOwnedKnowledgeBase(userId, knowledgeBaseId);

        // 改写阶段：复用现有改写服务（无历史时其内部透传原问题）
        long rewriteStart = System.nanoTime();
        String rewrittenQuestion = queryRewriteService.rewrite(question, List.of(), userId);
        boolean rewritten = !rewrittenQuestion.equals(question);
        long rewriteMs = elapsedMs(rewriteStart);

        // 召回阶段：query embedding + 编排器统一检索（阈值过滤/rerankK 截断/补检均在其内部，
        // 与 Chat 绑库口径一致）；recallMs 覆盖编排全程。
        // SaaS 阶段二：生效口径经管线 loadParams 从配置中心（A6/A7/A8）读取，与编排器同源
        long recallStart = System.nanoTime();
        KnowledgeRetrievalPipeline.RetrievalParams params =
                KnowledgeRetrievalPipeline.loadParams(configService, knowledgeBase, FALLBACK_TOP_K);
        int topK = params.topK();
        float[] queryEmbedding = embeddingService.embed(List.of(rewrittenQuestion), userId).get(0);
        RetrievalOutcome outcome = knowledgeRagOrchestrator.orchestrate(
                rewrittenQuestion, queryEmbedding, knowledgeBase, userId);
        List<ChunkSearchResult> chunks = outcome.candidates();
        long recallMs = elapsedMs(recallStart);
        List<KnowledgeRetrievalTestResponse.IterationInfo> iterations = toIterationInfos(outcome.iterations());
        KnowledgeRetrievalTestResponse.AgentInfo agentInfo = new KnowledgeRetrievalTestResponse.AgentInfo(
                outcome.retryStatus(), outcome.degradationReason());

        // 重排阶段：占位实现，不重排，仅确认截断结果（保证口径与 Chat 一致）
        long rerankStart = System.nanoTime();
        boolean rerankEnabled = Boolean.TRUE.equals(params.rerankEnabled());
        long rerankMs = elapsedMs(rerankStart);

        KnowledgeRetrievalTestResponse.UsedConfig usedConfig = new KnowledgeRetrievalTestResponse.UsedConfig(
                topK,
                params.similarityThreshold(),
                params.rerankEnabled(),
                params.rerankTopN()
        );
        KnowledgeRetrievalTestResponse.RewriteInfo rewriteInfo = new KnowledgeRetrievalTestResponse.RewriteInfo(
                question,
                rewrittenQuestion,
                rewritten,
                rewritten ? "llm" : "passthrough"
        );
        KnowledgeRetrievalTestResponse.RerankInfo rerankInfo = new KnowledgeRetrievalTestResponse.RerankInfo(
                params.rerankEnabled(),
                "placeholder",
                rerankEnabled ? RERANK_PLACEHOLDER_NOTE : RERANK_DISABLED_NOTE
        );

        // 拒答：命中为空或全部低于阈值，不调用答案生成
        if (chunks.isEmpty()) {
            return new KnowledgeRetrievalTestResponse(
                    rewriteInfo,
                    List.of(),
                    rerankInfo,
                    REJECTION_ANSWER,
                    true,
                    List.of(),
                    usedConfig,
                    new KnowledgeRetrievalTestResponse.Timings(rewriteMs, recallMs, rerankMs, 0L),
                    iterations,
                    agentInfo
            );
        }

        // 答案阶段：复用问答链路同一 ChatModel 生成带编号引用的答案；
        // 引用解析带 knowledgeBaseId，A17 片段长度走 KB 级覆盖
        int snippetLength = resolveSnippetLength(knowledgeBaseId);
        long answerStart = System.nanoTime();
        String answer = generateAnswer(rewrittenQuestion, chunks);
        List<SourceResponse> citations =
                citationParsingService.parseAndValidate(answer, chunks, knowledgeBaseId);
        long answerMs = elapsedMs(answerStart);

        return new KnowledgeRetrievalTestResponse(
                rewriteInfo,
                toRecallItems(chunks, snippetLength),
                rerankInfo,
                answer,
                false,
                citations,
                usedConfig,
                new KnowledgeRetrievalTestResponse.Timings(rewriteMs, recallMs, rerankMs, answerMs),
                iterations,
                agentInfo
        );
    }

    /**
     * 将编排器轮次明细映射为响应 DTO（同形字段逐一复制）。
     */
    private List<KnowledgeRetrievalTestResponse.IterationInfo> toIterationInfos(List<RetrievalIteration> iterations) {
        List<KnowledgeRetrievalTestResponse.IterationInfo> items = new ArrayList<>(iterations.size());
        for (RetrievalIteration iteration : iterations) {
            items.add(new KnowledgeRetrievalTestResponse.IterationInfo(
                    iteration.round(),
                    iteration.query(),
                    iteration.hits(),
                    iteration.sufficient(),
                    iteration.reason(),
                    iteration.elapsedMs()
            ));
        }
        return items;
    }

    /**
     * 生成带编号引用的答案：系统提示要求模型仅依据文档作答并使用 [1]..[n] 编号，
     * 与 Chat 链路 buildPrompt 的核心约定一致（无多轮历史与长期记忆）。
     */
    private String generateAnswer(String question, List<ChunkSearchResult> chunks) {
        StringBuilder system = new StringBuilder(
                "你只能根据提供的文档内容回答。\n"
                        + "如果文档没有相关信息，回答“文档中没有找到相关信息”。\n"
                        + "引用必须使用系统提供的编号 [1]..[" + chunks.size() + "]。\n"
                        + "禁止自行生成不存在的编号。\n"
        );
        for (int i = 0; i < chunks.size(); i++) {
            ChunkSearchResult chunk = chunks.get(i);
            system.append("\n[")
                    .append(i + 1)
                    .append("] 《")
                    .append(chunk.filename())
                    .append("》 ")
                    .append(locationText(chunk))
                    .append("\n")
                    .append(chunk.content())
                    .append("\n");
        }
        List<Message> messages = List.of(
                new SystemMessage(system.toString()),
                new UserMessage(question)
        );
        var response = chatModel.call(new Prompt(messages));
        String text = response.getResult().getOutput().getText();
        return text == null ? "" : text;
    }

    /**
     * 将截断后的命中列表转换为召回明细（含相似度与内容摘要，摘要长度取 A17 生效值）。
     */
    private List<KnowledgeRetrievalTestResponse.RecallItem> toRecallItems(List<ChunkSearchResult> chunks,
                                                                          int snippetLength) {
        List<KnowledgeRetrievalTestResponse.RecallItem> items = new ArrayList<>(chunks.size());
        for (ChunkSearchResult chunk : chunks) {
            items.add(new KnowledgeRetrievalTestResponse.RecallItem(
                    chunk.chunkId(),
                    chunk.documentId(),
                    chunk.filename(),
                    chunk.pageStart(),
                    chunk.pageEnd(),
                    chunk.locationLabel(),
                    chunk.distance(),
                    1 - chunk.distance(),
                    truncate(chunk.content(), snippetLength)
            ));
        }
        return items;
    }

    /**
     * 按定位单位拼出位置文案，与 Chat 链路口径一致。
     */
    private String locationText(ChunkSearchResult chunk) {
        String label = chunk.locationLabel() == null ? "页" : chunk.locationLabel();
        int start = chunk.pageStart();
        int end = chunk.pageEnd();
        String range = start == end ? String.valueOf(start) : start + "-" + end;
        if (label.startsWith("工作表")) {
            return label + " 第 " + range + " 行";
        }
        return "第 " + range + " " + label;
    }

    /**
     * A17 引用片段长度解析（SaaS 阶段二）：KB 层级覆盖优先，读取失败回退内置默认 120，
     * 不中断检索测试（平台护栏已钳制 40~500）。
     */
    private int resolveSnippetLength(Long knowledgeBaseId) {
        TenantContext.WorkspaceContext context = TenantContext.get();
        try {
            Long length = configService.getLong(
                    context == null ? null : context.tenantId(),
                    context == null ? null : context.workspaceId(),
                    ConfigScope.RESOURCE_TYPE_KB,
                    knowledgeBaseId,
                    ConfigKeyRegistry.A17_CITATION_SNIPPET_LENGTH.configKey());
            return length != null ? Math.toIntExact(length) : DEFAULT_SNIPPET_LENGTH;
        } catch (Exception e) {
            log.warn("A17 引用片段长度读取失败，回退内置默认 {} knowledgeBaseId={}",
                    DEFAULT_SNIPPET_LENGTH, knowledgeBaseId, e);
            return DEFAULT_SNIPPET_LENGTH;
        }
    }

    // 将过长的片段内容截断为摘要，末尾补省略号（截断长度来自 A17 生效值）
    private String truncate(String content, int snippetLength) {
        if (content.length() <= snippetLength) {
            return content;
        }
        return content.substring(0, snippetLength) + "...";
    }

    private long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
