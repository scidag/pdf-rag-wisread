package com.wisread.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.ConfigScope;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.quota.QuotaDefaults;
import com.wisread.quota.QuotaService;
import com.wisread.service.DocumentService;
import com.wisread.service.DocumentProcessingService;
import com.wisread.service.MinioStorageService;

import com.wisread.dto.DocumentResponse;
import com.wisread.entity.Document;
import com.wisread.entity.DocumentJob;
import com.wisread.exception.ApiException;
import com.wisread.model.DocumentType;
import com.wisread.repository.DocumentChunkRepository;
import com.wisread.repository.DocumentJobRepository;
import com.wisread.repository.DocumentRepository;
import com.wisread.repository.ProjectRepository;
import com.wisread.tenant.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

/**
 * 文档服务实现（DocumentServiceImpl）。
 *
 * <p>实现要点：
 * <ul>
 *   <li>上传入口：负责参数校验、MinIO 存储、创建 {@code Document}(UPLOADED) 与
 *       {@code DocumentJob}(PENDING) 记录，并同步触发 {@code DocumentProcessingService} 异步处理。</li>
 *   <li>业务约束（SaaS 阶段二走配置中心/配额引擎，需求文档 5.2/5.3/5.19/10.4）：
 *       A1 单文件大小上限（租户级）、A18 文件类型白名单（租户级）、A2 单项目文档数上限
 *       （Tenant/PROJECT 层级）、document_count/storage_bytes/embedding_tokens 配额预检。</li>
 *   <li>删除：同时清理 MinIO 中的对象与数据库元数据，避免孤儿文件。</li>
 * </ul>
 */
@Service
public class DocumentServiceImpl implements DocumentService {

    private static final Logger log = LoggerFactory.getLogger(DocumentServiceImpl.class);

    // 单文件大小上限兜底（A1 配置缺失时；与 V13 种子 100MB 一致），超出返回 413
    private static final long FALLBACK_MAX_FILE_SIZE = 100L * 1024 * 1024;
    // 单项目文档数量上限兜底（A2 配置缺失时；与 V13 种子 5 一致），超出返回 400
    private static final long FALLBACK_MAX_DOCUMENTS_PER_PROJECT = 5;

    private final DocumentRepository documentRepository;
    private final DocumentJobRepository documentJobRepository;
    private final DocumentChunkRepository documentChunkRepository;
    private final ProjectRepository projectRepository;
    private final MinioStorageService minioStorageService;
    private final DocumentProcessingService documentProcessingService;
    private final ConfigService configService;
    private final QuotaService quotaService;

    public DocumentServiceImpl(
            DocumentRepository documentRepository,
            DocumentJobRepository documentJobRepository,
            DocumentChunkRepository documentChunkRepository,
            ProjectRepository projectRepository,
            MinioStorageService minioStorageService,
            DocumentProcessingService documentProcessingService,
            ConfigService configService,
            QuotaService quotaService
    ) {
        this.documentRepository = documentRepository;
        this.documentJobRepository = documentJobRepository;
        this.documentChunkRepository = documentChunkRepository;
        this.projectRepository = projectRepository;
        this.minioStorageService = minioStorageService;
        this.documentProcessingService = documentProcessingService;
        this.configService = configService;
        this.quotaService = quotaService;
    }

    /**
     * 上传文档（RAG 知识入库的入口）。
     *
     * <p>流程（需求文档 10.4 配额预检流程）：校验项目与文件 → A1 大小/A18 类型白名单 →
     * 读字节校验文件头 → A2 单项目文档数上限 → document_count/storage_bytes/embedding_tokens
     * 配额预检 → 存入 MinIO → 落库 Document(UPLOADED) 与 DocumentJob(PENDING) → 触发异步解析。
     */
    @Transactional
    public DocumentResponse upload(Long userId, Long projectId, MultipartFile file) {
        // 项目必填，决定知识归属
        if (projectId == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "projectId is required");
        }
        projectRepository.findByUserIdAndIdAndDeletedAtIsNull(userId, projectId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "project not found"));

        // 文件必须存在
        if (file == null || file.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "file is required");
        }
        // 写路径上下文：A 类配置与配额预检都按租户/空间维度读取
        TenantContext.WorkspaceContext context = TenantContext.require();
        Long tenantId = context.tenantId();
        Long workspaceId = context.workspaceId();

        // A1 单文件大小上限（租户级覆盖 → 平台默认；spring.servlet.multipart 全局 100MB 上限仍生效，
        // 此处做租户级更严限制；需求文档 5.2：超限返回 413）
        Long a1Limit = configService.getLong(tenantId, ConfigKeyRegistry.A1_UPLOAD_FILE_MAX_BYTES.configKey());
        long maxFileSize = a1Limit != null ? a1Limit : FALLBACK_MAX_FILE_SIZE;
        if (file.getSize() > maxFileSize) {
            log.warn("文档上传超过 A1 大小上限 userId={} projectId={} filename={} size={}B limit={}B",
                    userId, projectId, file.getOriginalFilename(), file.getSize(), maxFileSize);
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "文件大小超过限制（单文件上限 " + maxFileSize + " 字节）");
        }

        // 先按扩展名识别支持的文档类型，避免把不支持的压缩包读进内存
        DocumentType documentType = DocumentType.fromFilename(file.getOriginalFilename());
        if (documentType == null) {
            throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "unsupported document type; supported: pdf, docx, xlsx, txt, md");
        }

        // A18 上传文件类型白名单（租户级，平台允许子集已由护栏钳制；需求文档 5.19，超白名单返回 400）
        JsonNode a18Whitelist = configService.getJson(tenantId,
                ConfigKeyRegistry.A18_UPLOAD_FILE_TYPES.configKey());
        if (a18Whitelist != null && a18Whitelist.isArray() && a18Whitelist.size() > 0
                && !containsText(a18Whitelist, documentType.value())) {
            log.warn("文档上传类型不在 A18 白名单 userId={} projectId={} fileType={} allowed={}",
                    userId, projectId, documentType.value(), a18Whitelist);
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "文件类型 ." + documentType.value() + " 不在允许范围内，允许类型：" + a18Whitelist);
        }

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException exception) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "failed to read uploaded file");
        }
        // 再校验真实文件头，避免伪装扩展名绕过校验
        if (!matchesMagic(bytes, documentType)) {
            throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "file content does not match its " + documentType.value() + " extension");
        }
        // A2 单项目文档数上限（Tenant/PROJECT 层级覆盖；需求文档 5.3，超限返回 400）
        Long a2Limit = configService.getLong(tenantId, workspaceId,
                ConfigScope.RESOURCE_TYPE_PROJECT, projectId,
                ConfigKeyRegistry.A2_PROJECT_DOCUMENT_LIMIT.configKey());
        long maxDocumentsPerProject = a2Limit != null ? a2Limit : FALLBACK_MAX_DOCUMENTS_PER_PROJECT;
        long currentCount = documentRepository.countByProjectId(projectId);
        if (currentCount >= maxDocumentsPerProject) {
            log.warn("文档上传达到 A2 项目文档数上限 userId={} projectId={} currentCount={} limit={}",
                    userId, projectId, currentCount, maxDocumentsPerProject);
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "project document limit of " + maxDocumentsPerProject + " reached");
        }

        // 配额预检（需求文档 10.4，MinIO 写入/落库前；embedding_tokens 为粗估值，仅预算拦截不写用量）
        quotaService.checkQuota(tenantId, workspaceId, QuotaDefaults.KEY_DOCUMENT_COUNT, 1);
        quotaService.checkQuota(tenantId, workspaceId, QuotaDefaults.KEY_STORAGE_BYTES, file.getSize());
        // 粗估口径：1 token ≈ 2 字节（中英混合经验值），文件字节 / 2；精确 token 数解析后由 A3 校验、实际计量由 Embedding 落库
        quotaService.checkQuota(tenantId, workspaceId, QuotaDefaults.KEY_EMBEDDING_TOKENS, file.getSize() / 2);
        log.info("文档上传配额预检通过 userId={} projectId={} tenantId={} workspaceId={} size={}B embeddingTokensRough={}",
                userId, projectId, tenantId, workspaceId, file.getSize(), file.getSize() / 2);

        // 用 userId/uuid 生成唯一对象键，避免文件名冲突
        String fileKey = userId + "/" + UUID.randomUUID() + documentType.extension();
        minioStorageService.putObject(fileKey, bytes, documentType.contentType());

        // 创建文档记录，初始状态 UPLOADED（待处理）
        Document document = new Document();
        document.setUserId(userId);
        // 需求 13.2 安全元数据：来源类型/信任等级由实体默认值落库，上传用户显式写入
        document.setUploadedBy(userId);
        // SaaS 阶段一：HTTP 写路径从请求上下文取租户/空间并显式落库（tenant_id 亦有拦截器兜底）
        document.setTenantId(tenantId);
        document.setWorkspaceId(workspaceId);
        document.setProjectId(projectId);
        document.setFilename(file.getOriginalFilename());
        document.setFileKey(fileKey);
        document.setFileSize((long) bytes.length);
        document.setFileType(documentType.value());
        document.setStatus("UPLOADED");
        documentRepository.insert(document);

        // 创建处理任务，初始状态 PENDING（由异步流水线接管）
        DocumentJob job = new DocumentJob();
        // document_jobs 在租户拦截器白名单中，租户/空间值从父文档行取，保证与文档一致
        job.setTenantId(document.getTenantId());
        job.setWorkspaceId(document.getWorkspaceId());
        job.setDocumentId(document.getId());
        job.setStatus("PENDING");
        documentJobRepository.insert(job);
        log.info("文档上传完成 documentId={} userId={} projectId={} workspaceId={} size={}B 状态流转 UPLOADED→PENDING",
                document.getId(), userId, projectId, document.getWorkspaceId(), document.getFileSize());

        // 同步触发异步处理（@Async 会在线程池后台执行）；
        // 提交失败时保持 PENDING，由定时恢复任务兜底，避免任务静默丢失
        try {
            documentProcessingService.processDocument(document.getId(), userId);
        } catch (RejectedExecutionException exception) {
            log.warn("document {} processing submission rejected, job stays PENDING for scheduled retry",
                    document.getId(), exception);
        }
        return toResponse(document);
    }

    /**
     * 列出某项目下的文档（按创建时间倒序）。
     */
    @Transactional(readOnly = true)
    public List<DocumentResponse> listByProject(Long userId, Long projectId) {
        projectRepository.findByUserIdAndIdAndDeletedAtIsNull(userId, projectId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "project not found"));
        return documentRepository.findByProjectIdOrderByCreatedAtDesc(projectId)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    /**
     * 列出当前用户全部文档（跨项目，按创建时间倒序）。
     */
    @Transactional(readOnly = true)
    public List<DocumentResponse> list(Long userId) {
        return documentRepository.findByUserIdOrderByCreatedAtDesc(userId)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    /**
     * 获取单篇文档详情。
     */
    @Transactional(readOnly = true)
    public DocumentResponse get(Long userId, Long documentId) {
        return toResponse(findOwnedDocument(userId, documentId));
    }

    @Transactional(readOnly = true)
    public DocumentContent openContent(Long userId, Long documentId) {
        // 归属校验后打开 MinIO 对象流，供控制器流式返回（避免大文件整体载入堆内存）
        Document document = findOwnedDocument(userId, documentId);
        MinioStorageService.StoredObject stored = minioStorageService.openObject(document.getFileKey());
        log.info("打开项目文档文件流 userId={} documentId={} size={}B", userId, documentId, stored.size());
        return new DocumentContent(stored.stream(), stored.size());
    }

    /**
     * 删除文档（需求 13.3 软删除）：文档行保留（deleted_at 标记 + 状态 DELETED），
     * 历史 answer_sources 引用可溯源；chunk、MinIO 对象即时清理，
     * chunk 已删即不再参与检索；软删除文档经查询过滤后对用户不可见、不可重试。
     */
    @Transactional
    public void delete(Long userId, Long documentId) {
        Document document = findOwnedDocument(userId, documentId);
        // 先删对象存储中的实际文件
        minioStorageService.deleteObject(document.getFileKey());
        // 清理 Chunk（软删除文档不再参与向量检索），文档行保留供历史引用溯源
        documentChunkRepository.deleteByDocumentId(document.getId());
        document.setStatus("DELETED");
        document.setDeletedAt(Instant.now());
        documentRepository.updateById(document);
        log.info("文档软删除完成 documentId={} userId={} projectId={} 状态置为 DELETED chunks与MinIO已清理",
                document.getId(), userId, document.getProjectId());
    }

    /**
     * 校验文档归属当前用户（及项目），防止越权访问。
     */
    private Document findOwnedDocument(Long userId, Long documentId) {
        Document document = documentRepository.findByUserIdAndId(userId, documentId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "document not found"));
        if (document.getProjectId() != null) {
            projectRepository.findByUserIdAndIdAndDeletedAtIsNull(userId, document.getProjectId())
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "project not found"));
        }
        return document;
    }

    /**
     * 判断 A18 白名单 JSON 数组是否包含指定文档类型（大小写不敏感）。
     */
    private boolean containsText(JsonNode arrayNode, String value) {
        for (JsonNode item : arrayNode) {
            if (value.equalsIgnoreCase(item.asText())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 校验文件头与扩展名是否一致。PDF 以 %PDF 开头，DOCX/XLSX 以 ZIP 的 PK 魔数开头；
     * TXT/MD 没有固定魔数，按已识别的扩展名放行。
     */
    private boolean matchesMagic(byte[] bytes, DocumentType type) {
        if (type == DocumentType.PDF) {
            return bytes.length >= 4
                    && bytes[0] == '%'
                    && bytes[1] == 'P'
                    && bytes[2] == 'D'
                    && bytes[3] == 'F';
        }
        if (type == DocumentType.DOCX || type == DocumentType.XLSX) {
            return bytes.length >= 2 && bytes[0] == 'P' && bytes[1] == 'K';
        }
        return true;
    }

    private DocumentResponse toResponse(Document document) {
        return new DocumentResponse(
                document.getId(),
                document.getProjectId(),
                document.getFilename(),
                document.getFileType(),
                document.getFileSize(),
                document.getPageCount(),
                document.getTokenCount(),
                document.getStatus(),
                document.getErrorMessage(),
                document.getCreatedAt(),
                document.getUpdatedAt()
        );
    }
}

