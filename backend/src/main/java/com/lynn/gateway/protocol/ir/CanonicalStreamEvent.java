package com.lynn.gateway.protocol.ir;

import tools.jackson.databind.JsonNode;

/** 网关内部统一 SSE 流式事件模型。 */
public sealed interface CanonicalStreamEvent {

    record MessageStart(String id, String model) implements CanonicalStreamEvent {}

    record TextDelta(String text) implements CanonicalStreamEvent {}

    record ReasoningDelta(String text) implements CanonicalStreamEvent {}

    record ToolCallStart(int index, String id, String name) implements CanonicalStreamEvent {}

    record ToolCallArgsDelta(int index, String id, String name, String argumentsDelta) implements CanonicalStreamEvent {}

    /** 工具调用在单个 chunk 内一次性完整到达（例如 Gemini 原生 functionCall）。 */
    record ToolCallComplete(int index, String id, String name, JsonNode arguments) implements CanonicalStreamEvent {}

    record UsageDelta(CanonicalUsage usage) implements CanonicalStreamEvent {}

    record MessageEnd(StopReason stopReason) implements CanonicalStreamEvent {}
}
