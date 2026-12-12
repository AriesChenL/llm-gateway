package com.lynn.gateway.protocol.ir;

import tools.jackson.databind.JsonNode;

/** 内部统一工具（Function）定义。 */
public record CanonicalTool(String name, String description, JsonNode parametersSchema) {}
