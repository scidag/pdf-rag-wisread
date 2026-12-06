package com.wisread.internal;

import com.wisread.exception.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 内部服务接口鉴权单元测试（需求文档 14.4：服务间认证、默认禁用）。
 */
class InternalApiControllerTest {

    private InternalApiService internalApiService;
    private InternalApiController controller;
    private MockHttpServletRequest request;

    @BeforeEach
    void setUp() {
        internalApiService = mock(InternalApiService.class);
        request = new MockHttpServletRequest();
        request.setRequestURI("/internal/documents/1/retry");
        request.addHeader("X-Internal-Source", "tenant-admin");
    }

    @Test
    void rejectsWhenTokenNotConfigured() {
        controller = new InternalApiController(internalApiService, "");

        assertThatThrownBy(() -> controller.retryDocument(1L, 10L, 30L, request))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
        verify(internalApiService, never()).retryDocument(anyLong(), anyLong(), anyLong());
    }

    @Test
    void rejectsWrongToken() {
        controller = new InternalApiController(internalApiService, "secret-token");
        request.addHeader("X-Internal-Token", "wrong-token");

        assertThatThrownBy(() -> controller.retryDocument(1L, 10L, 30L, request))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
        verify(internalApiService, never()).retryDocument(anyLong(), anyLong(), anyLong());
    }

    @Test
    void passesWithCorrectToken() {
        controller = new InternalApiController(internalApiService, "secret-token");
        request.addHeader("X-Internal-Token", "secret-token");
        when(internalApiService.retryDocument(10L, 30L, 1L))
                .thenReturn(java.util.Map.of("documentId", 1L, "status", "RETRIGGERED"));

        var response = controller.retryDocument(1L, 10L, 30L, request);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("status", "RETRIGGERED");
    }
}
