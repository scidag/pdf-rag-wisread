package com.wisread.configcenter.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wisread.configcenter.ConfigChangedMessage;
import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.ConfigScope;
import com.wisread.configcenter.ConfigValueType;
import com.wisread.entity.PlatformConfig;
import com.wisread.entity.ResourceConfig;
import com.wisread.entity.TenantConfig;
import com.wisread.exception.ApiException;
import com.wisread.repository.PlatformConfigRepository;
import com.wisread.repository.ResourceConfigRepository;
import com.wisread.repository.TenantConfigRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 多级配置中心核心服务（文档 4.4）。
 *
 * <p>读取链路：resource_config → tenant_config → platform_config（config_value 为 NULL 用
 * default_value）→ 注册表内置兜底，合并结果经平台护栏校验（越界钳制到边界并 WARN）。
 *
 * <p>缓存：本地 ConcurrentHashMap，条目 TTL 60s；写操作后经 Redis pub/sub
 * （频道 {@link #CHANNEL_CONFIG_CHANGED}）广播失效，订阅方收到消息后失效对应本地条目。
 * Redis 不可用时降级为仅 TTL 兜底（WARN + 失败计数）。
 *
 * <p>缓存条目带维度（tenantId / workspaceId / resourceType / resourceId / configKey），
 * 失效按维度匹配：平台级清空全部，租户级失效该租户全部，资源级仅失效该资源。
 */
@Service
public class ConfigService {

    private static final Logger log = LoggerFactory.getLogger(ConfigService.class);

    /** 配置失效广播频道。 */
    public static final String CHANNEL_CONFIG_CHANGED = "wisread:config:changed";

    /** 本地缓存条目 TTL（毫秒）。 */
    private static final long CACHE_TTL_MS = 60_000L;

    /** 缓存 key 前缀：平台级单键。 */
    private static final String PREFIX_PLATFORM = "p";
    /** 缓存 key 前缀：租户级单键。 */
    private static final String PREFIX_TENANT = "t";
    /** 缓存 key 前缀：资源级单键。 */
    private static final String PREFIX_RESOURCE = "r";
    /** 缓存 key 前缀：全量有效配置。 */
    private static final String PREFIX_ALL = "a";
    /** 缓存 key 前缀：平台护栏边界（min/max）。 */
    private static final String PREFIX_BOUNDS = "b";

    /**
     * 本地缓存条目：值 + 维度（供失效匹配）+ 过期时间。
     * present=false 表示该层无覆盖（负缓存），同样参与 TTL。
     */
    private record CacheEntry(Long tenantId, Long workspaceId, String resourceType, Long resourceId,
                              String configKey, boolean present, String value, long expiresAt) {
    }

    private final PlatformConfigRepository platformConfigRepository;
    private final TenantConfigRepository tenantConfigRepository;
    private final ResourceConfigRepository resourceConfigRepository;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate stringRedisTemplate;

    /** 本地配置缓存。 */
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();
    /** 广播发送失败计数（Redis 不可用降级为 TTL 兜底）。 */
    private final AtomicLong publishFailureCount = new AtomicLong();
    /** 广播消费/失效失败计数。 */
    private final AtomicLong invalidationFailureCount = new AtomicLong();

    public ConfigService(PlatformConfigRepository platformConfigRepository,
                         TenantConfigRepository tenantConfigRepository,
                         ResourceConfigRepository resourceConfigRepository,
                         ObjectMapper objectMapper,
                         StringRedisTemplate stringRedisTemplate) {
        this.platformConfigRepository = platformConfigRepository;
        this.tenantConfigRepository = tenantConfigRepository;
        this.resourceConfigRepository = resourceConfigRepository;
        this.objectMapper = objectMapper;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    // ------------------------------------------------------------------
    // 读取链路（文档 4.4）
    // ------------------------------------------------------------------

    /**
     * 按分层合并读取单个配置的生效值（资源级 → 租户级 → 平台级 → 内置兜底），
     * 结果经平台护栏校验（越界钳制后返回，绝不返回越界值）。
     *
     * @param tenantId     租户 ID（可空，空则跳过租户层）
     * @param workspaceId  工作空间 ID（资源级查询条件）
     * @param resourceType KB / PROJECT（可空）
     * @param resourceId   资源 ID（与 resourceType 成对出现）
     * @param configKey    配置键（未知键抛 400）
     * @return 生效值（JSON 文本）；各层均无值时返回 null（如 A14/A15/A16 未配置且无内置兜底）
     */
    public String getRawConfig(Long tenantId, Long workspaceId, String resourceType, Long resourceId,
                               String configKey) {
        ConfigKeyRegistry def = ConfigKeyRegistry.require(configKey);
        JsonNode merged = resolveMerged(tenantId, workspaceId, resourceType, resourceId, def);
        return applyGuardrails(def, merged);
    }

    /** typed 便捷方法：按 LONG 读取。 */
    public Long getLong(Long tenantId, Long workspaceId, String resourceType, Long resourceId, String configKey) {
        JsonNode node = getJson(tenantId, workspaceId, resourceType, resourceId, configKey);
        return node != null && node.isNumber() ? node.longValue() : null;
    }

    /** typed 便捷方法：按 DOUBLE 读取。 */
    public Double getDouble(Long tenantId, Long workspaceId, String resourceType, Long resourceId, String configKey) {
        JsonNode node = getJson(tenantId, workspaceId, resourceType, resourceId, configKey);
        return node != null && node.isNumber() ? node.doubleValue() : null;
    }

    /** typed 便捷方法：按 BOOLEAN 读取。 */
    public Boolean getBoolean(Long tenantId, Long workspaceId, String resourceType, Long resourceId, String configKey) {
        JsonNode node = getJson(tenantId, workspaceId, resourceType, resourceId, configKey);
        return node != null && node.isBoolean() ? node.booleanValue() : null;
    }

    /** typed 便捷方法：按 JSON（JsonNode）读取；无值返回 null。 */
    public JsonNode getJson(Long tenantId, Long workspaceId, String resourceType, Long resourceId, String configKey) {
        return parseJson(getRawConfig(tenantId, workspaceId, resourceType, resourceId, configKey));
    }

    // 租户级便捷重载（仅租户层 + 平台层合并，业务代码最常用）

    public Long getLong(Long tenantId, String configKey) {
        return getLong(tenantId, null, null, null, configKey);
    }

    public Double getDouble(Long tenantId, String configKey) {
        return getDouble(tenantId, null, null, null, configKey);
    }

    public Boolean getBoolean(Long tenantId, String configKey) {
        return getBoolean(tenantId, null, null, null, configKey);
    }

    public JsonNode getJson(Long tenantId, String configKey) {
        return getJson(tenantId, null, null, null, configKey);
    }

    /**
     * 19 项有效配置一次性返回（AI 配置中心页用），同样经护栏钳制。
     * 批量 3 次查询加载三层后内存合并，结果整体缓存 60s。
     */
    public Map<String, JsonNode> getAllEffective(Long tenantId, Long workspaceId,
                                                 String resourceType, Long resourceId) {
        if (resourceType != null && !ConfigScope.isKnownResourceType(resourceType)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "非法资源类型: " + resourceType);
        }
        String cacheKey = PREFIX_ALL + ":" + tenantId + ":" + workspaceId + ":"
                + orDash(resourceType) + ":" + orDash(resourceId);
        CacheEntry dims = new CacheEntry(tenantId, workspaceId, resourceType, resourceId, null, true, null, 0);
        String json = cachedGet(cacheKey, dims, () -> serialize(loadAllEffective(tenantId, workspaceId, resourceType, resourceId)));
        Map<String, JsonNode> result = new LinkedHashMap<>();
        JsonNode node = parseJson(json);
        if (node != null && node.isObject()) {
            node.fields().forEachRemaining(field -> result.put(field.getKey(), field.getValue()));
        }
        return result;
    }

    /** 全量有效配置加载（无缓存，三层各一次查询 + 内存合并 + 护栏钳制）。 */
    private Map<String, JsonNode> loadAllEffective(Long tenantId, Long workspaceId,
                                                   String resourceType, Long resourceId) {
        Map<String, PlatformConfig> platformRows = new LinkedHashMap<>();
        for (PlatformConfig row : platformConfigRepository.selectList(null)) {
            platformRows.put(row.getConfigKey(), row);
        }
        Map<String, TenantConfig> tenantRows = new LinkedHashMap<>();
        if (tenantId != null) {
            for (TenantConfig row : tenantConfigRepository.findByTenantId(tenantId)) {
                tenantRows.put(row.getConfigKey(), row);
            }
        }
        Map<String, ResourceConfig> resourceRows = new LinkedHashMap<>();
        boolean resourceLookup = tenantId != null && workspaceId != null
                && ConfigScope.isKnownResourceType(resourceType) && resourceId != null;
        if (resourceLookup) {
            for (ResourceConfig row : resourceConfigRepository.findByResource(tenantId, workspaceId, resourceType, resourceId)) {
                resourceRows.put(row.getConfigKey(), row);
            }
        }

        Map<String, JsonNode> result = new LinkedHashMap<>();
        for (ConfigKeyRegistry def : ConfigKeyRegistry.values()) {
            JsonNode value = null;
            // 资源级：仅对该键声明支持且类型匹配的资源生效（resource_config 无 enabled 列）
            if (resourceLookup && def.scope().supportsResource(resourceType)) {
                ResourceConfig rc = resourceRows.get(def.configKey());
                if (rc != null) {
                    value = parseJson(rc.getConfigValue());
                }
            }
            // 租户级
            if (value == null && tenantId != null) {
                TenantConfig tc = tenantRows.get(def.configKey());
                if (tc != null && Boolean.TRUE.equals(tc.getEnabled())) {
                    value = parseJson(tc.getConfigValue());
                }
            }
            // 平台级：config_value 为 NULL 时用 default_value；禁用则跳过
            if (value == null) {
                PlatformConfig pc = platformRows.get(def.configKey());
                if (pc != null && Boolean.TRUE.equals(pc.getEnabled())) {
                    value = parseJson(pc.getConfigValue() != null ? pc.getConfigValue() : pc.getDefaultValue());
                }
            }
            // 注册表内置兜底
            if (value == null) {
                value = parseJson(def.builtinDefault());
            }
            // 平台护栏
            PlatformConfig pc = platformRows.get(def.configKey());
            JsonNode min = pc != null ? parseJson(pc.getMinValue()) : null;
            JsonNode max = pc != null ? parseJson(pc.getMaxValue()) : null;
            value = clampToBounds(def.configKey(), def.valueType(), value, min, max);
            result.put(def.configKey(), value);
        }
        log.debug("全量有效配置已加载 tenantId={} workspaceId={} resourceType={} resourceId={} keys={}",
                tenantId, workspaceId, resourceType, resourceId, result.size());
        return result;
    }

    /** 单键分层解析（资源级 → 租户级 → 平台级 → 内置兜底），每层带缓存。 */
    private JsonNode resolveMerged(Long tenantId, Long workspaceId, String resourceType, Long resourceId,
                                   ConfigKeyRegistry def) {
        String raw;
        if (resourceType != null && resourceId != null) {
            if (!ConfigScope.isKnownResourceType(resourceType)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "非法资源类型: " + resourceType);
            }
            if (def.scope().supportsResource(resourceType)) {
                String cacheKey = PREFIX_RESOURCE + ":" + tenantId + ":" + workspaceId + ":"
                        + resourceType + ":" + resourceId + ":" + def.configKey();
                CacheEntry dims = new CacheEntry(tenantId, workspaceId, resourceType, resourceId, def.configKey(), true, null, 0);
                raw = cachedGet(cacheKey, dims, () -> loadResourceValue(tenantId, workspaceId, resourceType, resourceId, def.configKey()));
                JsonNode node = parseJson(raw);
                if (node != null) {
                    return node;
                }
            }
        }
        if (tenantId != null) {
            String cacheKey = PREFIX_TENANT + ":" + tenantId + ":" + def.configKey();
            CacheEntry dims = new CacheEntry(tenantId, null, null, null, def.configKey(), true, null, 0);
            raw = cachedGet(cacheKey, dims, () -> loadTenantValue(tenantId, def.configKey()));
            JsonNode node = parseJson(raw);
            if (node != null) {
                return node;
            }
        }
        String cacheKey = PREFIX_PLATFORM + ":" + def.configKey();
        CacheEntry dims = new CacheEntry(null, null, null, null, def.configKey(), true, null, 0);
        raw = cachedGet(cacheKey, dims, () -> loadPlatformValue(def.configKey()));
        JsonNode node = parseJson(raw);
        if (node != null) {
            return node;
        }
        // 注册表内置兜底（不缓存，纯内存）
        return parseJson(def.builtinDefault());
    }

    private String loadResourceValue(Long tenantId, Long workspaceId, String resourceType, Long resourceId, String configKey) {
        ResourceConfig row = resourceConfigRepository.findUnique(tenantId, workspaceId, resourceType, resourceId, configKey);
        return row != null ? row.getConfigValue() : null;
    }

    private String loadTenantValue(Long tenantId, String configKey) {
        TenantConfig row = tenantConfigRepository.findByTenantIdAndConfigKey(tenantId, configKey);
        return row != null && Boolean.TRUE.equals(row.getEnabled()) ? row.getConfigValue() : null;
    }

    /** 平台层生效值：config_value 为 NULL 时用 default_value；行缺失或禁用返回 null。 */
    private String loadPlatformValue(String configKey) {
        PlatformConfig row = platformConfigRepository.findByConfigKey(configKey);
        if (row == null || !Boolean.TRUE.equals(row.getEnabled())) {
            return null;
        }
        return row.getConfigValue() != null ? row.getConfigValue() : row.getDefaultValue();
    }

    // ------------------------------------------------------------------
    // 平台护栏（越界钳制，绝不返回越界值）
    // ------------------------------------------------------------------

    /** 合并结果经平台护栏钳制后返回 JSON 文本。 */
    private String applyGuardrails(ConfigKeyRegistry def, JsonNode value) {
        if (value == null) {
            return null;
        }
        JsonNode clamped = clampWithCachedBounds(def, value);
        return clamped == null ? null : asText(clamped);
    }

    /** 从缓存读取平台 min/max 边界并钳制。 */
    private JsonNode clampWithCachedBounds(ConfigKeyRegistry def, JsonNode value) {
        String cacheKey = PREFIX_BOUNDS + ":" + def.configKey();
        CacheEntry dims = new CacheEntry(null, null, null, null, def.configKey(), true, null, 0);
        String boundsJson = cachedGet(cacheKey, dims, () -> loadPlatformBounds(def.configKey()));
        JsonNode bounds = parseJson(boundsJson);
        JsonNode min = bounds == null ? null : bounds.get("min");
        JsonNode max = bounds == null ? null : bounds.get("max");
        if (min == null && max == null) {
            return value;
        }
        return clampToBounds(def.configKey(), def.valueType(), value, min, max);
    }

    /** 加载平台护栏边界为 {"min":..., "max":...} JSON 文本（均可能为 null 字段）。 */
    private String loadPlatformBounds(String configKey) {
        PlatformConfig row = platformConfigRepository.findByConfigKey(configKey);
        ObjectNode bounds = objectMapper.createObjectNode();
        bounds.set("min", row != null ? parseJson(row.getMinValue()) : null);
        bounds.set("max", row != null ? parseJson(row.getMaxValue()) : null);
        return asText(bounds);
    }

    /**
     * 平台护栏钳制：LONG/DOUBLE 数值钳到边界；JSON 对象按字段钳制（min/max 中出现的数值字段）；
     * JSON 数组仅保留平台允许子集（A18）；BOOLEAN/STRING 无护栏。异常时返回原值并 WARN。
     */
    public JsonNode clampToBounds(String configKey, ConfigValueType type, JsonNode value, JsonNode min, JsonNode max) {
        if (value == null) {
            return null;
        }
        try {
            return switch (type) {
                case LONG -> clampNumber(value, min, max, true, configKey);
                case DOUBLE -> clampNumber(value, min, max, false, configKey);
                case JSON -> clampJson(value, min, max, configKey);
                default -> value; // BOOLEAN / STRING 无护栏
            };
        } catch (Exception e) {
            log.warn("配置护栏钳制异常，返回原值 key={}", configKey, e);
            return value;
        }
    }

    private JsonNode clampNumber(JsonNode value, JsonNode min, JsonNode max, boolean integral, String configKey) {
        if (!value.isNumber()) {
            return value;
        }
        BigDecimal v = value.decimalValue();
        BigDecimal lo = min != null && min.isNumber() ? min.decimalValue() : null;
        BigDecimal hi = max != null && max.isNumber() ? max.decimalValue() : null;
        if (lo != null && v.compareTo(lo) < 0) {
            log.warn("配置值低于平台护栏下限，已钳制 key={} value={} min={}", configKey, v, lo);
            return integral ? new LongNode(lo.longValueExact()) : new DoubleNode(lo.doubleValue());
        }
        if (hi != null && v.compareTo(hi) > 0) {
            log.warn("配置值超出平台护栏上限，已钳制 key={} value={} max={}", configKey, v, hi);
            return integral ? new LongNode(hi.longValueExact()) : new DoubleNode(hi.doubleValue());
        }
        return value;
    }

    private JsonNode clampJson(JsonNode value, JsonNode min, JsonNode max, String configKey) {
        if (value.isObject()) {
            ObjectNode result = ((ObjectNode) value).deepCopy();
            if (min != null && min.isObject()) {
                clampObjectFields(result, min, configKey, true);
            }
            if (max != null && max.isObject()) {
                clampObjectFields(result, max, configKey, false);
            }
            return result;
        }
        if (value.isArray() && max != null && max.isArray()) {
            // 平台允许子集（如 A18 文件类型白名单）：保留允许项，剔除越界项
            Set<String> allowed = new HashSet<>();
            max.forEach(item -> allowed.add(item.asText()));
            ArrayNode kept = objectMapper.createArrayNode();
            value.forEach(item -> {
                if (allowed.contains(item.asText())) {
                    kept.add(item);
                } else {
                    log.warn("JSON 配置项不在平台允许子集内，已剔除 key={} value={}", configKey, item.asText());
                }
            });
            return kept;
        }
        return value;
    }

    /** 按 min/max 对象中出现的数值字段逐字段钳制目标对象。 */
    private void clampObjectFields(ObjectNode target, JsonNode bounds, String configKey, boolean lower) {
        Iterator<Map.Entry<String, JsonNode>> fields = bounds.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode bound = field.getValue();
            JsonNode current = target.get(field.getKey());
            if (bound == null || !bound.isNumber() || current == null || !current.isNumber()) {
                continue;
            }
            int cmp = current.decimalValue().compareTo(bound.decimalValue());
            boolean violated = lower ? cmp < 0 : cmp > 0;
            if (violated) {
                log.warn("JSON 配置字段越界，已钳制 key={} field={} value={} bound={} side={}",
                        configKey, field.getKey(), current.decimalValue(), bound.decimalValue(), lower ? "min" : "max");
                double d = bound.doubleValue();
                if (current.isIntegralNumber() && d == Math.rint(d)) {
                    target.put(field.getKey(), (long) d);
                } else {
                    target.put(field.getKey(), d);
                }
            }
        }
    }

    /**
     * 写入前护栏校验（与钳制同一套规则，但只报告不修改）。
     * 返回违规描述列表，空列表表示合法；供 ConfigAdminService 拒绝越界写入（400）。
     */
    public List<String> findGuardrailViolations(String configKey, ConfigValueType type,
                                                JsonNode value, JsonNode min, JsonNode max) {
        List<String> violations = new ArrayList<>();
        if (value == null) {
            return violations;
        }
        switch (type) {
            case LONG, DOUBLE -> {
                if (!value.isNumber()) {
                    return violations;
                }
                BigDecimal v = value.decimalValue();
                if (min != null && min.isNumber() && v.compareTo(min.decimalValue()) < 0) {
                    violations.add(configKey + " 低于平台下限 " + min.asText());
                }
                if (max != null && max.isNumber() && v.compareTo(max.decimalValue()) > 0) {
                    violations.add(configKey + " 超出平台上限 " + max.asText());
                }
            }
            case JSON -> {
                if (value.isObject()) {
                    checkJsonFieldBounds(configKey, value, min, "min", violations);
                    checkJsonFieldBounds(configKey, value, max, "max", violations);
                } else if (value.isArray() && max != null && max.isArray()) {
                    Set<String> allowed = new HashSet<>();
                    max.forEach(item -> allowed.add(item.asText()));
                    value.forEach(item -> {
                        if (!allowed.contains(item.asText())) {
                            violations.add(configKey + " 值 " + item.asText() + " 不在平台允许子集内");
                        }
                    });
                }
            }
            default -> {
                // BOOLEAN / STRING 无护栏
            }
        }
        return violations;
    }

    private void checkJsonFieldBounds(String configKey, JsonNode value, JsonNode bounds,
                                      String side, List<String> violations) {
        if (bounds == null || !bounds.isObject()) {
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = bounds.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode bound = field.getValue();
            JsonNode current = value.get(field.getKey());
            if (bound == null || !bound.isNumber() || current == null || !current.isNumber()) {
                continue;
            }
            int cmp = current.decimalValue().compareTo(bound.decimalValue());
            if ("min".equals(side) && cmp < 0) {
                violations.add(configKey + "." + field.getKey() + " 低于平台下限 " + bound.asText());
            } else if ("max".equals(side) && cmp > 0) {
                violations.add(configKey + "." + field.getKey() + " 超出平台上限 " + bound.asText());
            }
        }
    }

    // ------------------------------------------------------------------
    // 失效广播（Redis pub/sub）
    // ------------------------------------------------------------------

    /**
     * 写操作后的失效入口：先失效本节点缓存（写后立即读可见新值），再发 Redis 广播通知其他节点。
     * Redis 不可用时 WARN 降级为本地 TTL 兜底（不抛异常，写操作本身已成功）。
     */
    public void publishInvalidation(Long tenantId, Long workspaceId, String resourceType, Long resourceId,
                                    String configKey, Long version) {
        invalidateLocally(tenantId, workspaceId, resourceType, resourceId, configKey);
        try {
            ConfigChangedMessage message =
                    new ConfigChangedMessage(tenantId, workspaceId, resourceType, resourceId, configKey, version);
            stringRedisTemplate.convertAndSend(CHANNEL_CONFIG_CHANGED, serialize(message));
            log.info("配置失效广播已发送 key={} tenantId={} workspaceId={} resourceType={} resourceId={} version={}",
                    configKey, tenantId, workspaceId, resourceType, resourceId, version);
        } catch (Exception e) {
            publishFailureCount.incrementAndGet();
            log.warn("配置失效广播发送失败，降级为本地 TTL 兜底 key={} tenantId={}", configKey, tenantId, e);
        }
    }

    /** 广播消费入口（由 ConfigChangeSubscriber 调用）：失效对应本地缓存条目。 */
    public void onConfigChangedMessage(String body) {
        try {
            ConfigChangedMessage message = objectMapper.readValue(body, ConfigChangedMessage.class);
            int removed = invalidateLocally(message.tenantId(), message.workspaceId(),
                    message.resourceType(), message.resourceId(), message.configKey());
            log.debug("收到配置失效广播 key={} tenantId={} version={} 失效条目数={}",
                    message.configKey(), message.tenantId(), message.version(), removed);
        } catch (Exception e) {
            invalidationFailureCount.incrementAndGet();
            log.warn("配置失效广播处理失败，等待本地 TTL 兜底 bodyLength={}", body == null ? 0 : body.length(), e);
        }
    }

    /**
     * 按维度失效本地缓存并返回移除条目数。
     * 维度语义见 {@link ConfigChangedMessage}：tenantId=null 清空全部；resourceType=null 失效该租户全部；
     * 否则仅失效该资源。configKey=null 失效该维度下全部键（含全量条目）。
     */
    public int invalidateLocally(Long tenantId, Long workspaceId, String resourceType, Long resourceId, String configKey) {
        int removed = 0;
        Iterator<Map.Entry<String, CacheEntry>> iterator = cache.entrySet().iterator();
        while (iterator.hasNext()) {
            CacheEntry entry = iterator.next().getValue();
            if (shouldInvalidate(entry, tenantId, workspaceId, resourceType, resourceId, configKey)) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    private boolean shouldInvalidate(CacheEntry entry, Long tenantId, Long workspaceId,
                                     String resourceType, Long resourceId, String configKey) {
        // 全量条目 configKey 为 null，任何键变更都要失效
        if (configKey != null && entry.configKey() != null && !configKey.equals(entry.configKey())) {
            return false;
        }
        if (tenantId == null) {
            return true; // 平台级变更：清空全部
        }
        if (!tenantId.equals(entry.tenantId())) {
            return false;
        }
        if (resourceType != null) {
            // 资源级变更：仅失效该资源的条目
            return resourceType.equals(entry.resourceType())
                    && resourceId != null && resourceId.equals(entry.resourceId())
                    && workspaceId != null && workspaceId.equals(entry.workspaceId());
        }
        return true; // 租户级变更：失效该租户全部条目
    }

    /** 广播发送失败计数（供指标暴露）。 */
    public long getPublishFailureCount() {
        return publishFailureCount.get();
    }

    /** 广播消费失败计数（供指标暴露）。 */
    public long getInvalidationFailureCount() {
        return invalidationFailureCount.get();
    }

    // ------------------------------------------------------------------
    // 缓存与工具
    // ------------------------------------------------------------------

    /** 带负缓存的 60s TTL 缓存读取；loader 异常按外部依赖失败处理（ERROR + 500）。 */
    private String cachedGet(String cacheKey, CacheEntry dims, Supplier<String> loader) {
        CacheEntry entry = cache.get(cacheKey);
        long now = System.currentTimeMillis();
        if (entry != null && entry.expiresAt() > now) {
            return entry.present() ? entry.value() : null;
        }
        String value;
        try {
            value = loader.get();
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.error("配置缓存加载失败（外部依赖异常） cacheKey={}", cacheKey, e);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "config load failed");
        }
        cache.put(cacheKey, new CacheEntry(dims.tenantId(), dims.workspaceId(), dims.resourceType(),
                dims.resourceId(), dims.configKey(), value != null, value, now + CACHE_TTL_MS));
        return value;
    }

    /** JSON 文本解析；失败跳过该层（WARN，不打印值内容以防敏感 Prompt 泄露）。 */
    private JsonNode parseJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception e) {
            log.warn("配置值 JSON 解析失败，跳过该层", e);
            return null;
        }
    }

    private String serialize(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            log.error("配置序列化失败", e);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "config serialize failed");
        }
    }

    private String asText(JsonNode node) {
        return node == null ? null : node.toString();
    }

    private String orDash(String value) {
        return value == null ? "-" : value;
    }

    private String orDash(Long value) {
        return value == null ? "-" : value.toString();
    }
}
