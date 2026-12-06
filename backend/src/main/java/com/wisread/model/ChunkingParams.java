package com.wisread.model;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A5 分块与解析参数（配置键 a5_chunking_params，覆盖层级 Tenant/KB/Project）。
 *
 * <p>配置 JSON 字段为 {@code minChars/maxChars/overlap/targetTokens/maxUnits}（V13 种子口径，
 * 字段名沿用"字符"历史叫法，语义为 token 数，中文 1 字 ≈ 1 token）：
 * <ul>
 *   <li>minChars → {@code minTokens}：单块 token 下限；</li>
 *   <li>maxChars → {@code maxTokens}：单块 token 上限；</li>
 *   <li>overlap → {@code overlapTokens}：相邻块尾部重叠 token 数；</li>
 *   <li>targetTokens → {@code targetTokens}：解析聚合定位片段的目标 token 数；</li>
 *   <li>maxUnits → {@code maxUnitsPerSegment}：单个定位片段最大单元数。</li>
 * </ul>
 *
 * <p>平台护栏（min/max）由 ConfigService 钳制；跨字段关系校验（文档 5.6）在本类
 * {@link #of} 中执行，违规字段回退内置默认并 WARN。已有索引不自动重建。
 */
public record ChunkingParams(
        int minTokens,
        int maxTokens,
        int overlapTokens,
        int targetTokens,
        int maxUnitsPerSegment) {

    private static final Logger log = LoggerFactory.getLogger(ChunkingParams.class);

    /** 内置兜底默认值（与 V13 种子 / ConfigKeyRegistry.A5 内置兜底一致）。 */
    public static ChunkingParams defaults() {
        return new ChunkingParams(300, 512, 80, 350, 120);
    }

    /**
     * 按配置值构建并执行关系校验（文档 5.6）：
     * MIN &lt; MAX、OVERLAP &lt; MAX、TARGET &lt;= MAX、MAX_UNITS &gt; 0；
     * 违规字段回退内置默认并 WARN（护栏已钳单字段边界，这里兜跨字段关系）。
     */
    public static ChunkingParams of(int minTokens, int maxTokens, int overlapTokens,
                                    int targetTokens, int maxUnits) {
        int min = minTokens > 0 ? minTokens : 300;
        int max = maxTokens > min ? maxTokens : Math.max(min + 1, 512);
        int overlap = overlapTokens >= 0 && overlapTokens < max ? overlapTokens : 80;
        int target = targetTokens > 0 && targetTokens <= max ? targetTokens : 350;
        int units = maxUnits > 0 ? maxUnits : 120;
        if (min != minTokens || max != maxTokens || overlap != overlapTokens
                || target != targetTokens || units != maxUnits) {
            log.warn("A5 分块参数不满足校验规则，违规字段回退内置默认 min={} max={} overlap={} target={} maxUnits={}",
                    min, max, overlap, target, units);
        }
        return new ChunkingParams(min, max, overlap, target, units);
    }
}
