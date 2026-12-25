package com.lynn.gateway.protocol.ir;

import tools.jackson.databind.JsonNode;

/**
 * 内部统一工具（Function）定义。
 *
 * @param origin 由 Responses 的 custom / namespace 工具改写而来时，记录原始形态以便把调用还原；普通函数为 null
 */
public record CanonicalTool(String name, String description, JsonNode parametersSchema, Origin origin) {

    /** @param custom 自由文本输入的工具，改写成只有一个 {@code input} 字符串参数的函数 */
    public record Origin(boolean custom, String namespace, String name) {}

    public CanonicalTool(String name, String description, JsonNode parametersSchema) {
        this(name, description, parametersSchema, null);
    }
}
