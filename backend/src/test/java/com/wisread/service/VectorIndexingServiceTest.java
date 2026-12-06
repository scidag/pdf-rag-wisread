package com.wisread.service;

import com.wisread.configcenter.service.ConfigService;
import com.wisread.entity.User;
import com.wisread.entity.Workspace;
import com.wisread.model.ChunkSearchResult;
import com.wisread.repository.UserRepository;
import com.wisread.repository.WorkspaceRepository;
import com.wisread.service.impl.VectorIndexingServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VectorIndexingServiceTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private UserRepository userRepository;

    @Mock
    private WorkspaceRepository workspaceRepository;

    @Mock
    private ConfigService configService;

    private VectorIndexingService vectorIndexingService;

    @BeforeEach
    void setUp() {
        vectorIndexingService = new VectorIndexingServiceImpl(
                jdbcTemplate, userRepository, workspaceRepository, configService);
    }

    @Test
    void searchWithContentIsScopedToReadyProjectDocuments() {
        // TenantContext 缺失（单测线程）→ 按用户默认空间回退解析租户范围
        User user = new User();
        user.setDefaultWorkspaceId(7L);
        when(userRepository.findById(1L)).thenReturn(Optional.of(user));
        Workspace workspace = new Workspace();
        workspace.setTenantId(1L);
        workspace.setId(7L);
        when(workspaceRepository.findById(7L)).thenReturn(Optional.of(workspace));
        // 配置中心 getLong 需显式 stub 为 null：Mockito 默认对包装类型返回 0，会覆盖"未配置→回退调用方传参"语义
        when(configService.getLong(any(), any(), any(), any(), any())).thenReturn(null);

        when(jdbcTemplate.query(
                anyString(),
                ArgumentMatchers.<RowMapper<ChunkSearchResult>>any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
        )).thenReturn(List.of());

        vectorIndexingService.searchWithContent(1L, 7L, new float[]{0.1f}, 5);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        // varargs 顺序：向量, tenantId, workspaceId, userId, projectId, topK
        verify(jdbcTemplate).query(
                sqlCaptor.capture(),
                ArgumentMatchers.<RowMapper<ChunkSearchResult>>any(),
                any(),
                eq(1L),
                eq(7L),
                eq(1L),
                eq(7L),
                eq(5)
        );

        assertThat(sqlCaptor.getValue())
                .contains("JOIN documents d")
                .contains("d.project_id = ?")
                .contains("d.status = 'READY'")
                .contains("dc.user_id = ?");
    }
}
