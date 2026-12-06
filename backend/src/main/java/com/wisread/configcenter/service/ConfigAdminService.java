package com.wisread.configcenter.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.ConfigScope;
import com.wisread.configcenter.ConfigValueType;
import com.wisread.entity.ConfigChangeLog;
import com.wisread.entity.KnowledgeBase;
import com.wisread.entity.PlatformConfig;
import com.wisread.entity.Project;
import com.wisread.entity.ResourceConfig;
import com.wisread.entity.TenantConfig;
import com.wisread.exception.ApiException;
import com.wisread.repository.ConfigChangeLogRepository;
import com.wisread.repository.KnowledgeBaseRepository;
import com.wisread.repository.PlatformConfigRepository;
import com.wisread.repository.ProjectRepository;
import com.wisread.repository.ResourceConfigRepository;
import com.wisread.repository.TenantConfigRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 配置写入服务（三层级 upsert + 审计 + 失效广播）。
 *
 * <p>写入规则（文档 4.3 / 4.4）：
 * <ul>
 *   <li>键必须已注册（{@link ConfigKeyRegistry}），未知键 400；</li>
 *   <li>层级校验：键声明支持该层级才允许写（资源级还须资源类型匹配）；</li>
 *   <li>值校验：按注册表 valueType 解析（Jackson 校验失败 400）；</li>
 *   <li>护栏校验：超出 platform_config.min/max 直接拒绝（400），不静默钳制；</li>
 *   <li>资源归属校验：KB / PROJECT 必须属于当前租户 + 工作空间，否则 404；</li>
 *   <li>审计：写 config_change_logs，敏感键 old/new 脱敏为 "***"；</li>
 *   <li>广播：写后经 Redis pub/sub 失效各节点本地缓存。</li>
 * </ul>
 */
@Service
public class ConfigAdminService {

    private static final Logger log = LoggerFactory.getLogger(ConfigAdminService.class);

    private static final String LEVEL_PLATFORM = "PLATFORM";
    private static final String LEVEL_TENANT = "TENANT";
    private static final String LEVEL_RESOURCE = "RESOURCE";

    /** 审计日志中敏感值的脱敏占位（JSON 字符串字面量）。 */
    private static final String MASKED_VALUE = "\"***\"";

    private final PlatformConfigRepository platformConfigRepository;
    private final TenantConfigRepository tenantConfigRepository;
    private final ResourceConfigRepository resourceConfigRepository;
    private final ConfigChangeLogRepository configChangeLogRepository;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final ProjectRepository projectRepository;
    private final ConfigService configService;
    private final ObjectMapper objectMapper;

    public ConfigAdminService(PlatformConfigRepository platformConfigRepository,
                              TenantConfigRepository tenantConfigRepository,
                              ResourceConfigRepository resourceConfigRepository,
                              ConfigChangeLogRepository configChangeLogRepository,
                              KnowledgeBaseRepository knowledgeBaseRepository,
                              ProjectRepository projectRepository,
                              ConfigService configService,
                              ObjectMapper objectMapper) {
        this.platformConfigRepository = platformConfigRepository;
        this.tenantConfigRepository = tenantConfigRepository;
        this.resourceConfigRepository = resourceConfigRepository;
        this.configChangeLogRepository = configChangeLogRepository;
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.projectRepository = projectRepository;
        this.configService = configService;
        this.objectMapper = objectMapper;
    }

    /**
     * 平台级配置更新（仅平台管理员调用；Controller 侧由 SecurityConfig hasRole("ADMIN") 把关）。
     * 新值写入 config_value，超出自身 min/max 护栏拒绝。
     */
    public PlatformConfig updatePlatformConfig(String configKey, JsonNode value, Long operatorId, String changeReason) {
        ConfigKeyRegistry def = ConfigKeyRegistry.require(configKey);
        JsonNode node = parseValue(def, value);
        PlatformConfig row = platformConfigRepository.findByConfigKey(configKey);
        JsonNode min = row != null ? parseJson(row.getMinValue()) : null;
        JsonNode max = row != null ? parseJson(row.getMaxValue()) : null;
        rejectIfViolated(def, node, min, max);

        String canonical = canonicalize(def.valueType(), node);
        String oldValue;
        if (row == null) {
            // V13 已种子全部键；此处仅兜底防御（如种子被误删）
            row = new PlatformConfig();
            row.setConfigKey(configKey);
            row.setValueType(def.valueType().name());
            row.setConfigValue(canonical);
            row.setEnabled(true);
            row.setVersion(1L);
            row.setUpdatedBy(operatorId);
            platformConfigRepository.insert(row);
            oldValue = null;
            log.info("平台配置已创建 key={} version=1 operatorId={}", configKey, operatorId);
        } else {
            oldValue = row.getConfigValue();
            row.setConfigValue(canonical);
            row.setVersion((row.getVersion() == null ? 1L : row.getVersion()) + 1);
            row.setUpdatedBy(operatorId);
            platformConfigRepository.updateById(row);
            log.info("平台配置已更新 key={} version={} operatorId={}", configKey, row.getVersion(), operatorId);
        }
        writeChangeLog(def, LEVEL_PLATFORM, null, null, null, null, oldValue, canonical, operatorId, changeReason);
        configService.publishInvalidation(null, null, null, null, configKey, row.getVersion());
        return row;
    }

    /**
     * 租户级配置更新（upsert，version+1）。值超出平台护栏拒绝 400。
     */
    public TenantConfig updateTenantConfig(Long tenantId, String configKey, JsonNode value,
                                           Long operatorId, String changeReason) {
        ConfigKeyRegistry def = ConfigKeyRegistry.require(configKey);
        // 所有注册键均声明 Tenant 层级（scope 枚举十必有 TENANT），此处显式校验作为护栏
        JsonNode node = parseValue(def, value);
        PlatformConfig platformRow = platformConfigRepository.findByConfigKey(configKey);
        JsonNode min = platformRow != null ? parseJson(platformRow.getMinValue()) : null;
        JsonNode max = platformRow != null ? parseJson(platformRow.getMaxValue()) : null;
        rejectIfViolated(def, node, min, max);

        String canonical = canonicalize(def.valueType(), node);
        TenantConfig row = tenantConfigRepository.findByTenantIdAndConfigKey(tenantId, configKey);
        String oldValue;
        if (row == null) {
            row = new TenantConfig();
            row.setTenantId(tenantId);
            row.setConfigKey(configKey);
            row.setConfigValue(canonical);
            row.setEnabled(true);
            row.setVersion(1L);
            row.setUpdatedBy(operatorId);
            tenantConfigRepository.insert(row);
            oldValue = null;
        } else {
            oldValue = row.getConfigValue();
            row.setConfigValue(canonical);
            row.setEnabled(true);
            row.setVersion((row.getVersion() == null ? 1L : row.getVersion()) + 1);
            row.setUpdatedBy(operatorId);
            tenantConfigRepository.updateById(row);
        }
        log.info("租户配置已更新 key={} tenantId={} version={} operatorId={}",
                configKey, tenantId, row.getVersion(), operatorId);
        writeChangeLog(def, LEVEL_TENANT, tenantId, null, null, null, oldValue, canonical, operatorId, changeReason);
        configService.publishInvalidation(tenantId, null, null, null, configKey, row.getVersion());
        return row;
    }

    /**
     * 资源级配置更新（KB / PROJECT，upsert，version+1）。
     * 校验：键支持该资源类型的层级 + 资源归属当前租户与工作空间（否则 404）。
     */
    public ResourceConfig updateResourceConfig(Long tenantId, Long workspaceId, String resourceType, Long resourceId,
                                               String configKey, JsonNode value, Long operatorId, String changeReason) {
        if (!ConfigScope.isKnownResourceType(resourceType)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "非法资源类型: " + resourceType);
        }
        ConfigKeyRegistry def = ConfigKeyRegistry.require(configKey);
        if (!def.scope().supportsResource(resourceType)) {
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "配置键 " + configKey + " 不支持 " + resourceType + " 级覆盖");
        }
        requireResourceOwned(tenantId, workspaceId, resourceType, resourceId);
        JsonNode node = parseValue(def, value);
        PlatformConfig platformRow = platformConfigRepository.findByConfigKey(configKey);
        JsonNode min = platformRow != null ? parseJson(platformRow.getMinValue()) : null;
        JsonNode max = platformRow != null ? parseJson(platformRow.getMaxValue()) : null;
        rejectIfViolated(def, node, min, max);

        String canonical = canonicalize(def.valueType(), node);
        ResourceConfig row = resourceConfigRepository.findUnique(tenantId, workspaceId, resourceType, resourceId, configKey);
        String oldValue;
        if (row == null) {
            row = new ResourceConfig();
            row.setTenantId(tenantId);
            row.setWorkspaceId(workspaceId);
            row.setResourceType(resourceType);
            row.setResourceId(resourceId);
            row.setConfigKey(configKey);
            row.setConfigValue(canonical);
            row.setVersion(1L);
            row.setUpdatedBy(operatorId);
            resourceConfigRepository.insert(row);
            oldValue = null;
        } else {
            oldValue = row.getConfigValue();
            row.setConfigValue(canonical);
            row.setVersion((row.getVersion() == null ? 1L : row.getVersion()) + 1);
            row.setUpdatedBy(operatorId);
            resourceConfigRepository.updateById(row);
        }
        log.info("资源级配置已更新 key={} tenantId={} workspaceId={} resourceType={} resourceId={} version={} operatorId={}",
                configKey, tenantId, workspaceId, resourceType, resourceId, row.getVersion(), operatorId);
        writeChangeLog(def, LEVEL_RESOURCE, tenantId, workspaceId, resourceType, resourceId,
                oldValue, canonical, operatorId, changeReason);
        configService.publishInvalidation(tenantId, workspaceId, resourceType, resourceId, configKey, row.getVersion());
        return row;
    }

    /** 当前租户覆盖配置列表（PC 端展示用）。 */
    public List<TenantConfig> listTenantConfigs(Long tenantId) {
        return tenantConfigRepository.findByTenantId(tenantId);
    }

    /**
     * 资源归属校验：KB / PROJECT 必须存在、未删除且属于当前租户与工作空间，否则统一 404
     * （v3.1 越权策略：不泄露资源存在性）。
     */
    private void requireResourceOwned(Long tenantId, Long workspaceId, String resourceType, Long resourceId) {
        if (ResourceConfig.TYPE_KB.equals(resourceType)) {
            KnowledgeBase kb = knowledgeBaseRepository.selectOne(
                    new LambdaQueryWrapper<KnowledgeBase>()
                            .eq(KnowledgeBase::getId, resourceId)
                            .eq(KnowledgeBase::getTenantId, tenantId)
                            .eq(KnowledgeBase::getWorkspaceId, workspaceId)
                            .isNull(KnowledgeBase::getDeletedAt));
            if (kb == null) {
                log.info("资源级配置写入被拒：知识库不存在或不属于当前空间 tenantId={} workspaceId={} kbId={}",
                        tenantId, workspaceId, resourceId);
                throw new ApiException(HttpStatus.NOT_FOUND, "resource not found");
            }
        } else {
            Project project = projectRepository.selectOne(
                    new LambdaQueryWrapper<Project>()
                            .eq(Project::getId, resourceId)
                            .eq(Project::getTenantId, tenantId)
                            .eq(Project::getWorkspaceId, workspaceId)
                            .isNull(Project::getDeletedAt));
            if (project == null) {
                log.info("资源级配置写入被拒：项目不存在或不属于当前空间 tenantId={} workspaceId={} projectId={}",
                        tenantId, workspaceId, resourceId);
                throw new ApiException(HttpStatus.NOT_FOUND, "resource not found");
            }
        }
    }

    /** 按注册表 valueType 校验值类型；Jackson 解析失败/类型不符返回 400。 */
    private JsonNode parseValue(ConfigKeyRegistry def, JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "配置值不能为空: " + def.configKey());
        }
        switch (def.valueType()) {
            case LONG -> {
                if (!value.isIntegralNumber() || !value.canConvertToLong()) {
                    throw badRequestType(def, "LONG 整数");
                }
            }
            case DOUBLE -> {
                if (!value.isNumber() || !Double.isFinite(value.doubleValue())) {
                    throw badRequestType(def, "DOUBLE 数值");
                }
            }
            case BOOLEAN -> {
                if (!value.isBoolean()) {
                    throw badRequestType(def, "BOOLEAN 布尔值");
                }
            }
            case STRING -> {
                if (!value.isTextual()) {
                    throw badRequestType(def, "STRING 字符串");
                }
            }
            case JSON -> {
                // 任意合法 JSON 节点均可（对象/数组/标量）
            }
        }
        return value;
    }

    private ApiException badRequestType(ConfigKeyRegistry def, String expected) {
        return new ApiException(HttpStatus.BAD_REQUEST,
                "配置键 " + def.configKey() + " 的值类型应为 " + expected);
    }

    /** 护栏违规直接拒绝（400），不静默钳制。 */
    private void rejectIfViolated(ConfigKeyRegistry def, JsonNode node, JsonNode min, JsonNode max) {
        List<String> violations = configService.findGuardrailViolations(def.configKey(), def.valueType(), node, min, max);
        if (!violations.isEmpty()) {
            log.info("配置写入被护栏拒绝 key={} violations={}", def.configKey(), violations);
            throw new ApiException(HttpStatus.BAD_REQUEST, "配置超出平台护栏: " + String.join("; ", violations));
        }
    }

    /** 写审计日志；敏感键 old/new 脱敏为 "***"。 */
    private void writeChangeLog(ConfigKeyRegistry def, String level, Long tenantId, Long workspaceId,
                                String resourceType, Long resourceId, String oldValue, String newValue,
                                Long operatorId, String changeReason) {
        ConfigChangeLog changeLog = new ConfigChangeLog();
        changeLog.setConfigLevel(level);
        changeLog.setTenantId(tenantId);
        changeLog.setWorkspaceId(workspaceId);
        changeLog.setResourceType(resourceType);
        changeLog.setResourceId(resourceId);
        changeLog.setConfigKey(def.configKey());
        changeLog.setOldValue(maskIfNeeded(def, oldValue));
        changeLog.setNewValue(maskIfNeeded(def, newValue));
        changeLog.setOperatorId(operatorId);
        changeLog.setChangeReason(changeReason);
        configChangeLogRepository.insert(changeLog);
        log.info("配置变更审计已记录 level={} key={} tenantId={} workspaceId={} resourceType={} resourceId={} operatorId={} sensitive={}",
                level, def.configKey(), tenantId, workspaceId, resourceType, resourceId, operatorId, def.sensitive());
    }

    private String maskIfNeeded(ConfigKeyRegistry def, String value) {
        if (value == null) {
            return null;
        }
        return def.sensitive() ? MASKED_VALUE : value;
    }

    /** 按值类型输出规范化 JSON 文本（存 JSONB；读取端按同规则解析）。 */
    private String canonicalize(ConfigValueType type, JsonNode node) {
        return switch (type) {
            case LONG -> String.valueOf(node.longValue());
            case DOUBLE -> Double.toString(node.doubleValue());
            case BOOLEAN -> String.valueOf(node.booleanValue());
            case STRING, JSON -> node.toString();
        };
    }

    private JsonNode parseJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception e) {
            log.warn("平台护栏 JSON 解析失败，跳过该侧校验", e);
            return null;
        }
    }
}
