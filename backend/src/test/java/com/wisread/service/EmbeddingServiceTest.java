package com.wisread.service;

import com.wisread.configcenter.service.ConfigService;
import com.wisread.quota.QuotaDefaults;
import com.wisread.quota.QuotaService;
import com.wisread.quota.UsageRecord;
import com.wisread.service.impl.EmbeddingServiceImpl;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.embedding.EmbeddingModel;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmbeddingServiceTest {

    @Test
    void splitsLargeBatchesIntoTwentyTexts() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(invocation -> {
            List<?> batch = invocation.getArgument(0);
            List<float[]> result = new ArrayList<>();
            for (int i = 0; i < batch.size(); i++) {
                result.add(new float[]{i});
            }
            return result;
        });

        // 配置中心 mock：getLong 返回 null 走内置兜底批量 20；配额引擎 mock 承接计量
        ConfigService configService = mock(ConfigService.class);
        QuotaService quotaService = mock(QuotaService.class);
        EmbeddingService service = new EmbeddingServiceImpl(model, new TokenCounter(), configService, quotaService, "test-embedding");
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 45; i++) {
            texts.add("text-" + i);
        }

        List<float[]> embeddings = service.embed(texts, 1L);

        assertThat(embeddings).hasSize(45);
        ArgumentCaptor<List<String>> captor = ArgumentCaptor.forClass(List.class);
        verify(model, times(3)).embed(captor.capture());
        assertThat(captor.getAllValues().get(0)).hasSize(20);
        assertThat(captor.getAllValues().get(1)).hasSize(20);
        assertThat(captor.getAllValues().get(2)).hasSize(5);
        // 每批调用完成后经配额引擎计量（tokenType=EMBEDDING，归属调用用户）
        ArgumentCaptor<UsageRecord> usageCaptor = ArgumentCaptor.forClass(UsageRecord.class);
        verify(quotaService, times(3)).recordUsage(usageCaptor.capture());
        assertThat(usageCaptor.getAllValues()).allSatisfy(record -> {
            assertThat(record.userId()).isEqualTo(1L);
            assertThat(record.tokenType()).isEqualTo(QuotaDefaults.TOKEN_TYPE_EMBEDDING);
            assertThat(record.model()).isEqualTo("test-embedding");
        });
    }
}
