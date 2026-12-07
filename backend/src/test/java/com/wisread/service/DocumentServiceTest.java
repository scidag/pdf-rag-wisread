package com.wisread.service;

import com.wisread.configcenter.service.ConfigService;
import com.wisread.entity.Document;
import com.wisread.entity.Project;
import com.wisread.exception.ApiException;
import com.wisread.quota.QuotaService;
import com.wisread.repository.DocumentChunkRepository;
import com.wisread.repository.DocumentJobRepository;
import com.wisread.repository.DocumentRepository;
import com.wisread.repository.ProjectRepository;
import com.wisread.service.impl.DocumentServiceImpl;
import com.wisread.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentCaptor;

@ExtendWith(MockitoExtension.class)
class DocumentServiceTest {

    @Mock
    private DocumentRepository documentRepository;

    @Mock
    private DocumentJobRepository documentJobRepository;

    @Mock
    private DocumentChunkRepository documentChunkRepository;

    @Mock
    private ProjectRepository projectRepository;

    @Mock
    private MinioStorageService minioStorageService;

    @Mock
    private DocumentProcessingService documentProcessingService;

    @Mock
    private ConfigService configService;

    @Mock
    private QuotaService quotaService;

    private DocumentService documentService;

    private static final Long USER_ID = 1L;
    private static final Long PROJECT_ID = 7L;

    @BeforeEach
    void setUp() {
        documentService = new DocumentServiceImpl(
                documentRepository,
                documentJobRepository,
                documentChunkRepository,
                projectRepository,
                minioStorageService,
                documentProcessingService,
                configService,
                quotaService
        );
        // 上传写路径经 TenantContext.require() 取租户/空间（A 类配置与配额预检维度），
        // 单测直接注入上下文，结束清理防线程复用串数据
        TenantContext.set(new TenantContext.WorkspaceContext(USER_ID, 100L, 200L, "OWNER"));
        // 配置中心 mock 默认对包装类型返回 0，会覆盖"未配置→内置兜底"语义；显式 stub 返回 null 走兜底
        lenient().when(configService.getLong(any(), any())).thenReturn(null);
        lenient().when(configService.getLong(any(), any(), any(), any(), any())).thenReturn(null);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private void mockProjectOwned() {
        Project project = new Project();
        ReflectionTestUtils.setField(project, "id", PROJECT_ID);
        when(projectRepository.findByUserIdAndIdAndDeletedAtIsNull(USER_ID, PROJECT_ID))
                .thenReturn(Optional.of(project));
    }

    @Test
    void uploadRejectsUnsupportedType() {
        mockProjectOwned();
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "archive.zip",
                "application/zip",
                "hello".getBytes()
        );

        assertThatThrownBy(() -> documentService.upload(USER_ID, PROJECT_ID, file))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
    }

    @Test
    void uploadAcceptsPlainTextAndPersistsFileType() {
        mockProjectOwned();
        when(documentRepository.countByProjectId(PROJECT_ID)).thenReturn(0L);
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "notes.txt",
                "text/plain",
                "智阅支持 TXT".getBytes()
        );

        documentService.upload(USER_ID, PROJECT_ID, file);

        ArgumentCaptor<Document> documentCaptor = ArgumentCaptor.forClass(Document.class);
        verify(documentRepository).insert(documentCaptor.capture());
        assertThat(documentCaptor.getValue().getFileType()).isEqualTo("txt");
        verify(minioStorageService).putObject(any(), any(byte[].class), eq("text/plain"));
    }

    @Test
    void uploadRejectsMismatchedDocxMagic() {
        mockProjectOwned();
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "notes.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "not a real docx".getBytes()
        );

        assertThatThrownBy(() -> documentService.upload(USER_ID, PROJECT_ID, file))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
    }

    @Test
    void uploadRejectsOversizeFile() {
        mockProjectOwned();
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "big.pdf",
                "application/pdf",
                new byte[100 * 1024 * 1024 + 1]
        );

        assertThatThrownBy(() -> documentService.upload(USER_ID, PROJECT_ID, file))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
    }

    @Test
    void uploadRejectsWhenProjectLimitReached() {
        mockProjectOwned();
        when(documentRepository.countByProjectId(PROJECT_ID)).thenReturn(5L);
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "doc.pdf",
                "application/pdf",
                "%PDF-1.7 test".getBytes()
        );

        assertThatThrownBy(() -> documentService.upload(USER_ID, PROJECT_ID, file))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("project document limit");
    }

    @Test
    void uploadRejectsWhenProjectNotFound() {
        when(projectRepository.findByUserIdAndIdAndDeletedAtIsNull(USER_ID, PROJECT_ID))
                .thenReturn(Optional.empty());

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "doc.pdf",
                "application/pdf",
                "%PDF-1.7 test".getBytes()
        );

        assertThatThrownBy(() -> documentService.upload(USER_ID, PROJECT_ID, file))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void getRejectsDocumentInDeletedProject() {
        Document document = new Document();
        document.setUserId(USER_ID);
        document.setProjectId(PROJECT_ID);
        ReflectionTestUtils.setField(document, "id", 10L);
        when(documentRepository.findByUserIdAndId(USER_ID, 10L))
                .thenReturn(Optional.of(document));
        when(projectRepository.findByUserIdAndIdAndDeletedAtIsNull(USER_ID, PROJECT_ID))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> documentService.get(USER_ID, 10L))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void getContentReadsOwnedDocumentPdf() throws Exception {
        Document document = new Document();
        document.setUserId(USER_ID);
        document.setFileKey("1/preview.pdf");
        when(documentRepository.findByUserIdAndId(USER_ID, 10L))
                .thenReturn(Optional.of(document));
        when(minioStorageService.openObject("1/preview.pdf")).thenReturn(
                new MinioStorageService.StoredObject(
                        new ByteArrayInputStream(new byte[]{1, 2, 3}), 3L
                )
        );

        DocumentService.DocumentContent content = documentService.openContent(USER_ID, 10L);

        assertThat(content.size()).isEqualTo(3L);
        assertThat(content.stream().readAllBytes()).containsExactly(1, 2, 3);
        verify(minioStorageService).openObject("1/preview.pdf");
    }

    @Test
    void deleteOnlyRemovesOwnedDocument() {
        when(documentRepository.findByUserIdAndId(1L, 99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> documentService.delete(1L, 99L))
                .isInstanceOf(ApiException.class)
                .extracting("status")
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void deleteOwnedDocumentRemovesMinioObject() {
        Document document = new Document();
        document.setUserId(1L);
        document.setFileKey("1/abc.pdf");
        ReflectionTestUtils.setField(document, "id", 10L);
        when(documentRepository.findByUserIdAndId(1L, 10L)).thenReturn(Optional.of(document));

        documentService.delete(1L, 10L);

        verify(minioStorageService).deleteObject("1/abc.pdf");
        verify(documentRepository).deleteById(10L);
    }
}
