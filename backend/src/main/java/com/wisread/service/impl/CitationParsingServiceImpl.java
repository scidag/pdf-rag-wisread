package com.wisread.service.impl;

import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.ConfigScope;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.dto.SourceResponse;
import com.wisread.model.ChunkSearchResult;
import com.wisread.service.CitationParsingService;
import com.wisread.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 引用解析与校验服务的实现。
 * 实现要点：用正则从答案中提取所有 [数字] 引用标记，去重并按“编号 i 对应第 i 个检索片段”
 * （1-based）的规则映射回真实 chunk；只输出那些编号确实落在检索结果范围内的来源，
 * 从而过滤掉模型可能编造的无效编号。来源内容截断为摘要长度以便前端展示。
 *
 * <p>SaaS 阶段二 A17（a17_citation_snippet_length，TENANT/KB）接线：片段截断长度从配置中心
 * 读取，知识库链（传 knowledgeBaseId）走 KB 层级覆盖，项目链走租户级；读取失败回退内置默认
 * 120（平台护栏已钳制到 40~500），不中断引用解析。
 */
@Service
public class CitationParsingServiceImpl implements CitationParsingService {

    private static final Logger log = LoggerFactory.getLogger(CitationParsingServiceImpl.class);

    // 匹配形如 [1]、[23] 的引用标记，捕获组为其中的数字编号
    private static final Pattern CITATION = Pattern.compile("\\[(\\d+)\\]");
    // A17 配置读取失败时的兜底截断长度（与注册表内置默认一致）
    private static final int DEFAULT_SNIPPET_LENGTH = 120;

    private final ConfigService configService;

    public CitationParsingServiceImpl(ConfigService configService) {
        this.configService = configService;
    }

    /**
     * 解析答案中的引用编号并校验其是否落在检索到的 chunks 内。
     * 为什么用 LinkedHashSet：既去重又保留答案中引用出现的顺序，使展示列表更贴近原文顺序。
     * 为什么按 i+1 映射：检索结果列表的下标 i 在生成时即对应模型应使用的编号 i+1，
     * 编号不在集合内（大于列表长度或答案未提及）的片段一律不展示，杜绝虚构引用。
     */
    public List<SourceResponse> parseAndValidate(String answer, List<ChunkSearchResult> retrievedChunks) {
        // 未传知识库上下文（ChatServiceImpl 双链路共用调用点），A17 走租户级读取
        return parseAndValidate(answer, retrievedChunks, null);
    }

    /**
     * 带 A17 资源层级的引用解析：知识库链传 knowledgeBaseId 走 KB 级覆盖，项目链传 null 走租户级。
     */
    public List<SourceResponse> parseAndValidate(String answer, List<ChunkSearchResult> retrievedChunks,
                                                 Long knowledgeBaseId) {
        Set<Integer> markers = new LinkedHashSet<>();
        Matcher matcher = CITATION.matcher(answer);
        while (matcher.find()) {
            markers.add(Integer.valueOf(matcher.group(1)));
        }

        int snippetLength = resolveSnippetLength(knowledgeBaseId);
        List<SourceResponse> sources = new ArrayList<>();
        for (int i = 0; i < retrievedChunks.size(); i++) {
            int marker = i + 1;
            // 只有当答案确实引用了这个编号，才把对应真实片段作为来源输出
            if (markers.contains(marker)) {
                ChunkSearchResult chunk = retrievedChunks.get(i);
                sources.add(new SourceResponse(
                        marker,
                        chunk.chunkId(),
                        chunk.documentId(),
                        chunk.filename(),
                        chunk.pageStart(),
                        chunk.pageEnd(),
                        chunk.locationLabel(),
                        // 内容截断为摘要，避免把整段 chunk 塞进引用面板
                        truncate(chunk.content(), snippetLength)
                ));
            }
        }
        return sources;
    }

    /**
     * A17 引用片段长度解析（SaaS 阶段二）：知识库链（knowledgeBaseId 非空）走 KB 层级覆盖，
     * 项目链走租户级；平台护栏已钳制 40~500。读取失败回退内置默认 120，不中断引用解析。
     */
    private int resolveSnippetLength(Long knowledgeBaseId) {
        TenantContext.WorkspaceContext context = TenantContext.get();
        try {
            Long length = configService.getLong(
                    context == null ? null : context.tenantId(),
                    context == null ? null : context.workspaceId(),
                    knowledgeBaseId != null ? ConfigScope.RESOURCE_TYPE_KB : null,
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
}
