package com.wisread.configcenter;

/**
 * 配置项覆盖层级（文档 5.1 总表「覆盖层级」列）。
 * 决定该键允许在哪些层级写入覆盖值，读取时按层级逐级回退。
 */
public enum ConfigScope {

    /** 仅租户级可覆盖（资源级写入直接拒绝）。 */
    TENANT_ONLY,

    /** 租户级 + 知识库（KB）级可覆盖。 */
    TENANT_KB,

    /** 租户级 + KB 级 + 项目（PROJECT）级均可覆盖。 */
    TENANT_KB_PROJECT;

    /** 资源类型常量：知识库。 */
    public static final String RESOURCE_TYPE_KB = "KB";

    /** 资源类型常量：项目。 */
    public static final String RESOURCE_TYPE_PROJECT = "PROJECT";

    /**
     * 判断该键是否支持指定资源类型的资源级覆盖。
     *
     * @param resourceType KB / PROJECT
     * @return true 表示允许在该资源类型上写资源级覆盖
     */
    public boolean supportsResource(String resourceType) {
        return switch (this) {
            case TENANT_ONLY -> false;
            case TENANT_KB -> RESOURCE_TYPE_KB.equals(resourceType);
            case TENANT_KB_PROJECT ->
                    RESOURCE_TYPE_KB.equals(resourceType) || RESOURCE_TYPE_PROJECT.equals(resourceType);
        };
    }

    /** 校验资源类型取值合法（KB / PROJECT），非法返回 false。 */
    public static boolean isKnownResourceType(String resourceType) {
        return RESOURCE_TYPE_KB.equals(resourceType) || RESOURCE_TYPE_PROJECT.equals(resourceType);
    }
}
