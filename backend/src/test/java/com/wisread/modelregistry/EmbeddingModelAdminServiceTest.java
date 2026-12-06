package com.wisread.modelregistry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.service.ConfigAdminService;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.entity.EmbeddingRebuildJob;
import com.wisread.entity.ModelRegistry;
import com.wisread.exception.ApiException;
import com.wisread.repository.EmbeddingRebuildJobRepository;
import com.wisread.repository.ModelRegistryRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A13 模型切换校验与切换流程单元测试（需求文档 5.14 模型变更规则）。
 */
class EmbeddingModelAdminServiceTest {

    private ModelRegistryRepository modelRegistryRepository;
    private EmbeddingRebuildJobRepository rebuildJobRepository;
    private ConfigService configService;
    private ConfigAdminService configAdminService;
    private EmbeddingShadowSwitchService shadowSwitchService;
    private EmbeddingRebuildJobRunner rebuildJobRunner;
    private JdbcTemplate jdbcTemplate;
    private ObjectMapper objectMapper;
    private EmbeddingModelAdminService service;

    private static final Long TENANT = 10L;
    private static final Long WORKSPACE = 20L;
    private static final Long USER = 30L;

    @BeforeEach
    void setUp() throws Exception {
        modelRegistryRepository = mock(ModelRegistryRepository.class);
        rebuildJobRepository = mock(EmbeddingRebuildJobRepository.class);
        configService = mock(ConfigService.class);
        configAdminService = mock(ConfigAdminService.class);
        shadowSwitchService = mock(EmbeddingShadowSwitchService.class);
        rebuildJobRunner = mock(EmbeddingRebuildJobRunner.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        objectMapper = new ObjectMapper();
        service = new EmbeddingModelAdminService(modelRegistryRepository, rebuildJobRepository,
                configService, configAdminService, shadowSwitchService, rebuildJobRunner,
                jdbcTemplate, objectMapper, "qwen3.7-text-embedding-flash");
        // 默认：租户 A13 生效模型 = 运行时默认模型；存量分块计数为 0
        when(configService.getJson(eq(TENANT), eq(ConfigKeyRegistry.A13_EMBEDDING_MODEL.configKey())))
                .thenReturn(objectMapper.readTree(
                        "{\"model\":\"qwen3.7-text-embedding-flash\",\"dimensions\":1024}"));
        when(jdbcTemplate.queryForObject(anyString(), eq(Long.class), anyLong(), any()))
                .thenReturn(0L);
        when(rebuildJobRepository.findActiveByTenantId(TENANT)).thenReturn(null);
    }

    private ModelRegistry registryModel(String name, Integer dimensions, boolean enabled, String provider) {
        ModelRegistry row = new ModelRegistry();
        row.setId(1L);
        row.setModelType(ModelRegistry.TYPE_EMBEDDING);
        row.setProvider(provider);
        row.setModelName(name);
        row.setDimensions(dimensions);
        row.setEnabled(enabled);
        return row;
    }

    @Test
    void rejectsModelNotInWhitelist() {
        when(modelRegistryRepository.selectOne(any())).thenReturn(null);

        assertThatThrownBy(() -> service.switchModel(TENANT, WORKSPACE, USER, "unknown-model", null))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
        verify(rebuildJobRepository, never()).insert(any(EmbeddingRebuildJob.class));
    }

    @Test
    void rejectsDisabledModel() {
        when(modelRegistryRepository.selectOne(any()))
                .thenReturn(registryModel("qwen3.7-text-embedding-flash", 1024, false, "dashscope"));

        assertThatThrownBy(() -> service.switchModel(TENANT, WORKSPACE, USER, "qwen3.7-text-embedding-flash", null))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void rejectsDimensionMismatch() {
        when(modelRegistryRepository.selectOne(any()))
                .thenReturn(registryModel("other-embedding", 768, true, "dashscope"));

        assertThatThrownBy(() -> service.switchModel(TENANT, WORKSPACE, USER, "other-embedding", null))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getMessage()).contains("维度不兼容");
                });
        verify(rebuildJobRepository, never()).insert(any(EmbeddingRebuildJob.class));
    }

    @Test
    void rejectsNonRuntimeProvider() {
        when(modelRegistryRepository.selectOne(any()))
                .thenReturn(registryModel("openai-embedding", 1024, true, "openai"));

        assertThatThrownBy(() -> service.switchModel(TENANT, WORKSPACE, USER, "openai-embedding", null))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void rejectsWhenActiveJobExists() {
        when(modelRegistryRepository.selectOne(any()))
                .thenReturn(registryModel("qwen3.7-text-embedding-v2", 1024, true, "dashscope"));
        EmbeddingRebuildJob active = new EmbeddingRebuildJob();
        active.setId(99L);
        active.setStatus(EmbeddingRebuildJob.STATUS_RUNNING);
        when(rebuildJobRepository.findActiveByTenantId(TENANT)).thenReturn(active);

        assertThatThrownBy(() -> service.switchModel(TENANT, WORKSPACE, USER, "qwen3.7-text-embedding-v2", null))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void rejectsUnchangedModelWithoutStaleChunks() {
        when(modelRegistryRepository.selectOne(any()))
                .thenReturn(registryModel("qwen3.7-text-embedding-flash", 1024, true, "dashscope"));

        assertThatThrownBy(() -> service.switchModel(TENANT, WORKSPACE, USER, "qwen3.7-text-embedding-flash", null))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void switchWritesConfigCreatesJobAndTriggersRunner() {
        when(modelRegistryRepository.selectOne(any()))
                .thenReturn(registryModel("qwen3.7-text-embedding-v2", 1024, true, "dashscope"));
        when(jdbcTemplate.queryForObject(anyString(), eq(Long.class), anyLong(), any()))
                .thenReturn(5L);
        when(rebuildJobRepository.insert(any(EmbeddingRebuildJob.class))).thenAnswer(invocation -> {
            invocation.getArgument(0, EmbeddingRebuildJob.class).setId(100L);
            return 1;
        });

        EmbeddingRebuildJob job = service.switchModel(TENANT, WORKSPACE, USER, "qwen3.7-text-embedding-v2", "升级模型");

        assertThat(job.getId()).isEqualTo(100L);
        assertThat(job.getStatus()).isEqualTo(EmbeddingRebuildJob.STATUS_PENDING);
        assertThat(job.getOldModel()).isEqualTo("qwen3.7-text-embedding-flash");
        assertThat(job.getTargetModel()).isEqualTo("qwen3.7-text-embedding-v2");
        assertThat(job.getTargetDimensions()).isEqualTo(1024);
        assertThat(job.getScopeProjectChunks()).isEqualTo(5L);
        assertThat(job.getScopeKbChunks()).isEqualTo(5L);
        // A13 租户配置已写入
        verify(configAdminService).updateTenantConfig(eq(TENANT),
                eq(ConfigKeyRegistry.A13_EMBEDDING_MODEL.configKey()), any(), eq(USER), anyString());
        // 异步重建已触发
        verify(rebuildJobRunner).runJob(100L);
    }

    @Test
    void cancelRejectsWhenNoActiveJob() {
        when(rebuildJobRepository.findActiveByTenantId(TENANT)).thenReturn(null);

        assertThatThrownBy(() -> service.cancel(TENANT, USER))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void cancelRejectsDuringSwitchingAndClearsShadowOtherwise() {
        EmbeddingRebuildJob switching = new EmbeddingRebuildJob();
        switching.setId(7L);
        switching.setStatus(EmbeddingRebuildJob.STATUS_SWITCHING);
        when(rebuildJobRepository.findActiveByTenantId(TENANT)).thenReturn(switching);
        assertThatThrownBy(() -> service.cancel(TENANT, USER))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));

        EmbeddingRebuildJob running = new EmbeddingRebuildJob();
        running.setId(8L);
        running.setStatus(EmbeddingRebuildJob.STATUS_RUNNING);
        when(rebuildJobRepository.findActiveByTenantId(TENANT)).thenReturn(running);
        EmbeddingRebuildJob cancelled = service.cancel(TENANT, USER);
        assertThat(cancelled.getStatus()).isEqualTo(EmbeddingRebuildJob.STATUS_CANCELLED);
        verify(shadowSwitchService).clearShadow(TENANT);
    }

    @Test
    void listModelsMarksWhitelistAndCurrent() {
        ModelRegistry current = registryModel("qwen3.7-text-embedding-flash", 1024, true, "dashscope");
        ModelRegistry other = registryModel("openai-embedding", 1024, true, "openai");
        when(modelRegistryRepository.selectList(any(LambdaQueryWrapper.class)))
                .thenReturn(List.of(current, other));

        EmbeddingModelAdminService.EmbeddingModelList list = service.listModels(TENANT);

        assertThat(list.models()).hasSize(2);
        assertThat(list.models().get(0).current()).isTrue();
        assertThat(list.models().get(0).runtimeAvailable()).isTrue();
        assertThat(list.models().get(1).runtimeAvailable()).isFalse();
        assertThat(list.currentModel()).isEqualTo("qwen3.7-text-embedding-flash");
        assertThat(list.currentDimensions()).isEqualTo(1024);
    }
}
