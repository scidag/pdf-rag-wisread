package com.wisread.service.impl;

import com.wisread.service.DocumentProcessingService;
import com.wisread.service.ChunkingService;
import com.wisread.service.EmbeddingService;
import com.wisread.service.MinioStorageService;
import com.wisread.service.DocumentParsingService;
import com.wisread.service.TokenCounter;
import com.wisread.service.VectorIndexingService;

import com.fasterxml.jackson.databind.JsonNode;
import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.ConfigScope;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.entity.Document;
import com.wisread.entity.DocumentJob;
import com.wisread.exception.ApiException;
import com.wisread.model.ChunkingParams;
import com.wisread.model.DocumentParsingResult;
import com.wisread.model.EmbeddingAttribution;
import com.wisread.model.PageText;
import com.wisread.model.TextChunk;
import com.wisread.repository.DocumentJobRepository;
import com.wisread.repository.DocumentRepository;
import com.wisread.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 文档处理异步流水线实现（DocumentProcessingServiceImpl）。
 *
 * <p>实现要点（@Async 后台执行，端到端数据流）：
 * <ol>
 *   <li>状态置为 PROCESSING/RUNNING，记录开始时间。</li>
 *   <li>从 MinIO 取回文件字节，按文档类型抽取文本（DocumentParsingService）。</li>
 *   <li>逐页分块（ChunkingService），累加 token 数并做全局上限校验（50 万）。</li>
 *   <li>对全部文本做 embedding，调用 VectorIndexingService 写入 pgvector。</li>
 *   <li>成功后状态机推进到 READY/SUCCEEDED，回写页数、token 数、embedding 模型版本。</li>
 * </ol>
 *
 * <p>失败重试：{@code handleFailure} 在 {@code retryCount < 1} 时清理已写向量、回退状态并重新处理一次；
 * 仍失败则置为 FAILED 并保留错误信息。无文本/扫描件文档直接以 422 失败。
 */
@Service
public class DocumentProcessingServiceImpl implements DocumentProcessingService {

    private static final Logger log = LoggerFactory.getLogger(DocumentProcessingServiceImpl.class);

    // 单文档 token 总量上限（A3 配置缺失时的内置兜底，超出视为不合规文档，直接失败）
    private static final int FALLBACK_MAX_TOKEN_COUNT = 500_000;
    // 自动重试次数兜底（A4 配置缺失时；0 表示不自动重试，需求文档 5.5）
    private static final int FALLBACK_RETRY_LIMIT = 2;

    private final DocumentRepository documentRepository;
    private final DocumentJobRepository documentJobRepository;
    private final DocumentParsingService documentParsingService;
    private final ChunkingService chunkingService;
    private final TokenCounter tokenCounter;
    private final EmbeddingService embeddingService;
    private final VectorIndexingService vectorIndexingService;
    private final MinioStorageService minioStorageService;
    private final ConfigService configService;
    private final String embeddingModelVersion;

    @org.springframework.beans.factory.annotation.Value("${wisread.document.run-timeout-ms:600000}")
    private long runTimeoutMs;

    public DocumentProcessingServiceImpl(
            DocumentRepository documentRepository,
            DocumentJobRepository documentJobRepository,
            DocumentParsingService documentParsingService,
            ChunkingService chunkingService,
            TokenCounter tokenCounter,
            EmbeddingService embeddingService,
            VectorIndexingService vectorIndexingService,
            MinioStorageService minioStorageService,
            ConfigService configService,
            @Value("${spring.ai.dashscope.embedding.options.model:qwen3.7-text-embedding-flash}") String embeddingModelVersion
    ) {
        this.documentRepository = documentRepository;
        this.documentJobRepository = documentJobRepository;
        this.documentParsingService = documentParsingService;
        this.chunkingService = chunkingService;
        this.tokenCounter = tokenCounter;
        this.embeddingService = embeddingService;
        this.vectorIndexingService = vectorIndexingService;
        this.minioStorageService = minioStorageService;
        this.configService = configService;
        this.embeddingModelVersion = embeddingModelVersion;
    }

    /**
     * 异步处理文档入口。
     *
     * <p>标注 {@code @Async("documentTaskExecutor")}，调用方（上传接口）不会阻塞，
     * 真正的流水线在 {@code documentTaskExecutor} 线程池中执行。
     */
    @Async("documentTaskExecutor")
    public void processDocument(Long documentId, Long userId) {
        processInternal(documentId, userId);
    }

    /**
     * 处理流水线核心。
     *
     * <p>依次完成：状态推进 → MinIO 取文件 → 解析定位片段 → 分块并累计 token →
     * token 上限校验 → 批量 embedding → 写入 pgvector → 状态推进到 READY。
     */
    private void processInternal(Long documentId, Long userId) {
        Document document = documentRepository.findByUserIdAndId(userId, documentId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "document not found"));
        DocumentJob job = documentJobRepository.findByDocumentId(documentId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "document job not found"));

        // 幂等：已完成任务直接跳过，避免重复向量化
        if ("READY".equals(document.getStatus()) && "SUCCEEDED".equals(job.getStatus())) {
            return;
        }
        // 原子抢占 PENDING -> RUNNING，避免并发重复处理
        if (documentJobRepository.claimPending(job.getId()) == 0) {
            return;
        }
        job.setStatus("RUNNING");
        job.setStartedAt(Instant.now());
        job.setErrorMessage(null);
        document.setStatus("PROCESSING");
        document.setErrorMessage(null);
        documentRepository.updateById(document);
        documentJobRepository.updateById(job);
        // 状态流转：documents/document_jobs 进入处理中
        log.info("文档开始处理 documentId={} userId={} workspaceId={} 状态流转 documents→PROCESSING document_jobs→RUNNING",
                documentId, userId, document.getWorkspaceId());

        try {
            // 幂等：重新处理前清理旧向量，避免部分失败后残留脏数据
            vectorIndexingService.deleteByDocumentId(documentId);
            // 从对象存储取回原始字节
            byte[] fileBytes = minioStorageService.getObject(document.getFileKey());
            // A5 分块与解析参数：资源级 PROJECT 覆盖 → 租户级 → 平台默认（异步链路从父文档行取租户值）
            ChunkingParams chunkingParams = resolveChunkingParams(
                    document.getTenantId(), document.getWorkspaceId(), null, document.getProjectId());
            // 按文档类型抽取定位片段
            DocumentParsingResult parsingResult = documentParsingService.parse(fileBytes, document.getFileType(), chunkingParams);
            List<PageText> pages = parsingResult.segments();
            // 所有定位片段均为空文本，视为扫描件/空文档，直接失败
            if (pages.stream().allMatch(page -> page.text().isBlank())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "scanned or empty document is not supported");
            }

            // 逐页分块，使用 nextChunkIndex 维持全局块序号连续
            List<TextChunk> chunks = new ArrayList<>();
            int nextChunkIndex = 0;
            int totalTokens = 0;
            for (PageText page : pages) {
                List<TextChunk> pageChunks = chunkingService.splitPage(page, nextChunkIndex, chunkingParams);
                chunks.addAll(pageChunks);
                nextChunkIndex += pageChunks.size();
                totalTokens += pageChunks.stream().mapToInt(TextChunk::tokenCount).sum();
            }
            // A3 单文档 token 上限（解析分块后才能得出精确值，需求文档 5.4 / 10.4）：
            // 超限任务直接置 FAILED（不重试、不进入 embedding，因而不产生配额扣减）
            Long a3Limit = configService.getLong(document.getTenantId(), document.getWorkspaceId(), null, null,
                    ConfigKeyRegistry.A3_DOCUMENT_TOKEN_LIMIT.configKey());
            int maxTokenCount = a3Limit != null ? a3Limit.intValue() : FALLBACK_MAX_TOKEN_COUNT;
            if (totalTokens > maxTokenCount) {
                failOnTokenLimit(document, job, totalTokens, maxTokenCount);
                return;
            }

            // 批量向量化并写入 pgvector（chunk 租户/空间/项目值从 document 行带入；
            // 用量归属同样从文档行显式传入，避免依赖异步线程的请求上下文）
            List<String> texts = chunks.stream().map(TextChunk::content).toList();
            List<float[]> embeddings = embeddingService.embed(texts, userId, new EmbeddingAttribution(
                    document.getTenantId(), document.getWorkspaceId(), null, document.getProjectId()));
            vectorIndexingService.saveChunks(document, chunks, embeddings, embeddingModelVersion);

            // 处理成功：回写元信息并推进状态机到 READY/SUCCEEDED
            document.setPageCount(parsingResult.locationCount());
            document.setTokenCount(totalTokens);
            document.setEmbeddingModelVersion(embeddingModelVersion);
            document.setStatus("READY");
            document.setErrorMessage(null);
            job.setStatus("SUCCEEDED");
            job.setFinishedAt(Instant.now());
            job.setErrorMessage(null);
            documentRepository.updateById(document);
            documentJobRepository.updateById(job);
            // 状态流转：索引完成
            log.info("文档索引完成 documentId={} userId={} workspaceId={} chunks={} totalTokens={} 状态流转 documents→READY document_jobs→SUCCEEDED",
                    documentId, userId, document.getWorkspaceId(), chunks.size(), totalTokens);
        } catch (Exception exception) {
            // 统一进入失败处理（含重试逻辑）
            handleFailure(document, job, exception);
        }
    }

    /**
     * A3 超限终局：任务直接置 FAILED（跳过自动重试——超限属不可恢复错误，需求文档 5.4/5.5），
     * 不进入 embedding 因而不产生配额扣减。
     */
    private void failOnTokenLimit(Document document, DocumentJob job, int totalTokens, int maxTokenCount) {
        String message = "document tokens " + totalTokens + " exceed limit " + maxTokenCount;
        log.warn("文档 token 超过 A3 上限，任务置 FAILED（不重试、不产生配额扣减） documentId={} userId={} workspaceId={} totalTokens={} limit={}",
                document.getId(), document.getUserId(), document.getWorkspaceId(), totalTokens, maxTokenCount);
        document.setStatus("FAILED");
        document.setErrorMessage(message);
        job.setStatus("FAILED");
        job.setFinishedAt(Instant.now());
        job.setErrorMessage(message);
        documentRepository.updateById(document);
        documentJobRepository.updateById(job);
    }

    /**
     * 解析 A5 分块与解析参数（a5_chunking_params，Tenant/KB/Project 层级）。
     * 异步链路从父文档行取租户/空间值；KB 链带 resourceType=KB、项目链带 resourceType=PROJECT。
     */
    private ChunkingParams resolveChunkingParams(Long tenantId, Long workspaceId, Long kbId, Long projectId) {
        String resourceType = kbId != null ? ConfigScope.RESOURCE_TYPE_KB
                : (projectId != null ? ConfigScope.RESOURCE_TYPE_PROJECT : null);
        Long resourceId = kbId != null ? kbId : projectId;
        JsonNode node = configService.getJson(tenantId, workspaceId, resourceType, resourceId,
                ConfigKeyRegistry.A5_CHUNKING_PARAMS.configKey());
        if (node == null || !node.isObject()) {
            return ChunkingParams.defaults();
        }
        return ChunkingParams.of(
                node.path("minChars").asInt(300),
                node.path("maxChars").asInt(512),
                node.path("overlap").asInt(80),
                node.path("targetTokens").asInt(350),
                node.path("maxUnits").asInt(120));
    }

    /**
     * A4 自动重试次数上限（a4_auto_retry_limit，租户级）：从文档行取租户值读配置，
     * 0 表示不自动重试；无租户值（理论不发生，内置兜底存在）回退默认 2。
     */
    private int resolveRetryLimit(Long tenantId) {
        Long limit = configService.getLong(tenantId, ConfigKeyRegistry.A4_AUTO_RETRY_LIMIT.configKey());
        return limit == null ? FALLBACK_RETRY_LIMIT : Math.max(0, limit.intValue());
    }

    /**
     * 失败处理与重试。
     *
     * <p>为什么：首次失败（retryCount 未达 A4 上限）先清理可能已写入的向量，回退状态到
     * UPLOADED/PENDING 再自动重试，提升偶发错误（如模型超时）的成功率；
     * 达到上限则置为 FAILED 并保留错误信息供前端展示。
     */
    @Transactional
    public void handleFailure(Document document, DocumentJob job, Exception exception) {
        int retryLimit = resolveRetryLimit(document.getTenantId());
        if (document.getRetryCount() < retryLimit) {
            log.warn("文档处理失败，准备自动重试 documentId={} userId={} attempt={} retryCount={} retryLimit={} reason={}",
                    document.getId(), document.getUserId(), job.getAttempt(), document.getRetryCount(), retryLimit,
                    exception.getMessage(), exception);
            // 清理上次可能已写入的部分向量，避免脏数据
            vectorIndexingService.deleteByDocumentId(document.getId());
            document.setRetryCount(document.getRetryCount() + 1);
            // 回退状态，等待下一次调度重试
            document.setStatus("UPLOADED");
            document.setErrorMessage(exception.getMessage());
            job.setAttempt(job.getAttempt() + 1);
            job.setStatus("PENDING");
            job.setStartedAt(null);
            job.setFinishedAt(null);
            job.setErrorMessage(exception.getMessage());
            documentRepository.updateById(document);
            documentJobRepository.updateById(job);
            // 立即重试一次
            processInternal(document.getId(), document.getUserId());
        } else {
            // 已达重试上限，标记为最终失败
            document.setStatus("FAILED");
            document.setErrorMessage(exception.getMessage());
            job.setStatus("FAILED");
            job.setFinishedAt(Instant.now());
            job.setErrorMessage(exception.getMessage());
            documentRepository.updateById(document);
            documentJobRepository.updateById(job);
            // 最终失败：ERROR 带堆栈
            log.error("文档处理最终失败 documentId={} userId={} workspaceId={} 状态流转 documents→FAILED document_jobs→FAILED",
                    document.getId(), document.getUserId(), document.getWorkspaceId(), exception);
        }
    }

    /**
     * 定时恢复卡死任务：回收长时间未开始的 PENDING，以及执行超时的 RUNNING。
     * SaaS 阶段一：调度线程无请求上下文，整体用 {@link TenantContext#runIgnored} 包裹，
     * 跳过租户拦截器注入；内部均按主键/父行（userId + documentId）定位，不产生跨租户读取。
     * ponytail: 顺序处理少量卡死任务，任务量上来后改独立调度线程/队列。
     */
    @Scheduled(fixedDelayString = "${wisread.document.recovery-interval-ms:30000}")
    public void recoverStuckJobs() {
        // 系统路径跳过租户注入：无请求上下文，按主键/父行操作
        log.warn("系统路径跳过租户注入：定时卡死恢复开始 recoverStuckJobs");
        TenantContext.runIgnored(this::recoverStuckJobsInternal);
    }

    private void recoverStuckJobsInternal() {
        Instant now = Instant.now();
        for (DocumentJob job : documentJobRepository.findPendingOlderThan(now.minus(Duration.ofSeconds(30)))) {
            Document document = documentRepository.findById(job.getDocumentId()).orElse(null);
            // A4：最大尝试次数 = 1 次首次 + 自动重试上限（租户配置）
            int maxAttempts = resolveRetryLimit(document == null ? null : document.getTenantId()) + 1;
            if (job.getAttempt() != null && job.getAttempt() >= maxAttempts) {
                job.setStatus("FAILED");
                job.setFinishedAt(Instant.now());
                job.setErrorMessage("max attempts reached");
                documentJobRepository.updateById(job);
                if (document != null) {
                    document.setStatus("FAILED");
                    document.setErrorMessage("max attempts reached");
                    documentRepository.updateById(document);
                }
                continue;
            }
            if (document != null) {
                processInternal(document.getId(), document.getUserId());
            }
        }
        for (DocumentJob job : documentJobRepository.findRunningOlderThan(now.minus(Duration.ofMillis(runTimeoutMs)))) {
            job.setStatus("PENDING");
            job.setAttempt((job.getAttempt() == null ? 0 : job.getAttempt()) + 1);
            job.setStartedAt(null);
            job.setErrorMessage("processing timeout, scheduled retry");
            documentJobRepository.updateById(job);
            documentRepository.findById(job.getDocumentId())
                    .ifPresent(document -> processInternal(document.getId(), document.getUserId()));
        }
    }
}
