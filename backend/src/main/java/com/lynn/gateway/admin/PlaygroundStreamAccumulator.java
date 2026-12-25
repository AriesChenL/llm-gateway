package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.PlaygroundChatResult.AssistantInfo;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.CanonicalUsage;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Playground 流式阶段累积器：汇总完整正文、思考过程、工具调用、原生结束原因与最终用量，
 * 供流式结束时组装标准入口合并 JSON 与助手摘要；同时提供 SSE 帧拆解辅助。
 */
final class PlaygroundStreamAccumulator {
    record ParsedSseFrame(String event, String data) {}

    private static final class ToolCallAcc {
        String id;
        String name;
        final StringBuilder args = new StringBuilder();
        JsonNode completeArgs;
    }

    private final String externalModel;
    private final ProtocolAdapter ingressAdapter;
    private final JsonMapper json;
    private final StringBuilder text = new StringBuilder();
    private final StringBuilder reasoning = new StringBuilder();
    private final Map<Integer, ToolCallAcc> toolCalls = new LinkedHashMap<>();
    private String id = "";
    private StopReason stopReason = StopReason.STOP;
    private String nativeFinishReason;
    private boolean finished;
    private CanonicalUsage usage = CanonicalUsage.EMPTY;

    PlaygroundStreamAccumulator(String externalModel, ProtocolAdapter ingressAdapter, JsonMapper json) {
        this.externalModel = externalModel;
        this.ingressAdapter = ingressAdapter;
        this.json = json;
    }

    /** 是否收到过结束标记；没有就说明内容被截断。 */
    boolean finished() {
        return finished;
    }

    void captureNativeFinishReason(JsonNode node) {
        String fr = ingressAdapter.extractNativeStreamFinishReason(node);
        if (fr != null && !fr.isEmpty()) {
            this.nativeFinishReason = fr;
        }
    }

    void accept(CanonicalStreamEvent event) {
        switch (event) {
            case CanonicalStreamEvent.MessageStart start -> {
                if (start.id() != null && !start.id().isEmpty()) this.id = start.id();
            }
            case CanonicalStreamEvent.TextDelta td -> text.append(td.text());
            case CanonicalStreamEvent.ReasoningDelta rd -> reasoning.append(rd.text());
            case CanonicalStreamEvent.ToolCallStart tc -> {
                ToolCallAcc acc = toolCalls.computeIfAbsent(tc.index(), _ -> new ToolCallAcc());
                acc.id = tc.id();
                acc.name = tc.name();
            }
            case CanonicalStreamEvent.ToolCallArgsDelta delta -> {
                ToolCallAcc acc = toolCalls.computeIfAbsent(delta.index(), _ -> new ToolCallAcc());
                if (acc.id == null || acc.id.isEmpty()) acc.id = delta.id();
                if (acc.name == null || acc.name.isEmpty()) acc.name = delta.name();
                acc.args.append(delta.argumentsDelta());
            }
            case CanonicalStreamEvent.ToolCallComplete tc -> {
                ToolCallAcc acc = toolCalls.computeIfAbsent(tc.index(), _ -> new ToolCallAcc());
                acc.id = tc.id();
                acc.name = tc.name();
                acc.completeArgs = tc.arguments();
            }
            case CanonicalStreamEvent.UsageDelta ud -> this.usage = ud.usage();
            case CanonicalStreamEvent.MessageEnd end -> {
                this.stopReason = end.stopReason();
                this.finished = true;
            }
        }
    }

    CanonicalUsage usage() {
        return usage;
    }

    CanonicalResponse toCanonicalResponse() {
        List<ContentPart> parts = new ArrayList<>();
        if (!reasoning.isEmpty()) parts.add(new ContentPart.ReasoningPart(reasoning.toString()));
        if (!text.isEmpty()) parts.add(new ContentPart.TextPart(text.toString()));
        for (ToolCallAcc tc : toolCalls.values()) {
            JsonNode args = tc.completeArgs != null ? tc.completeArgs : JsonNodeFactory.instance.objectNode();
            if (tc.completeArgs == null && !tc.args.isEmpty()) {
                try {
                    JsonNode parsed = json.readTree(tc.args.toString());
                    args = parsed.isObject() ? parsed : JsonNodeFactory.instance.objectNode().set("value", parsed);
                } catch (JacksonException ignored) {
                    args = JsonNodeFactory.instance.objectNode().put("_raw", tc.args.toString());
                }
            }
            parts.add(new ContentPart.ToolCallPart(tc.id, tc.name, args));
        }
        return new CanonicalResponse(id, externalModel, parts, stopReason, usage);
    }

    AssistantInfo toAssistantInfo() {
        String fr = nativeFinishReason != null && !nativeFinishReason.isEmpty()
                ? nativeFinishReason
                : ingressAdapter.formatStopReason(stopReason);
        return new AssistantInfo(text.toString(), reasoning.isEmpty() ? null : reasoning.toString(), fr);
    }

    static ParsedSseFrame parseEncodedSseFrame(String frame) {
        String event = null;
        StringBuilder data = new StringBuilder();
        for (String rawLine : frame.split("\r?\n")) {
            if (rawLine.startsWith("event:")) {
                event = rawLine.substring(6).trim();
            } else if (rawLine.startsWith("data:")) {
                String part = rawLine.substring(5);
                if (part.startsWith(" ")) part = part.substring(1);
                if (!data.isEmpty()) data.append('\n');
                data.append(part);
            }
        }
        return new ParsedSseFrame(event, data.toString());
    }
}
