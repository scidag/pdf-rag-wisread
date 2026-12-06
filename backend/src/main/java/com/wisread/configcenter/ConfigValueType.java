package com.wisread.configcenter;

/**
 * 配置值类型（platform_config.value_type，文档 4.3）。
 * 服务层按本类型对写入值做解析校验，读取时按类型提供 typed 便捷方法。
 */
public enum ConfigValueType {

    /** 长整型数值（JSONB 中存数字字面量）。 */
    LONG,

    /** 浮点数值（JSONB 中存数字字面量）。 */
    DOUBLE,

    /** 布尔值。 */
    BOOLEAN,

    /** 字符串（JSONB 中存 JSON 字符串）。 */
    STRING,

    /** 任意 JSON（对象 / 数组）。 */
    JSON
}
