package com.lynn.gateway.protocol;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalTool;
import com.lynn.gateway.protocol.ir.StopReason;
import com.lynn.gateway.protocol.ir.StreamDecoder;
import com.lynn.gateway.protocol.ir.StreamEncoder;
import jakarta.servlet.http.HttpServletRequest;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 厂商原生协议适配器（策略模式）。
 *
 * <p>入口端统一对外暴露 OpenAI Chat Completions {@code /v1/chat/completions}、OpenAI Responses {@code /v1/responses}
 * 与 Anthropic {@code /v1/messages}：同协议转发时走零损耗直通路径；跨协议转发时经网关内部统一 IR
 * （{@link CanonicalRequest} / {@link CanonicalResponse} /
 * {@link com.lynn.gateway.protocol.ir.CanonicalStreamEvent}）双向适配到全部 6 套官方标准上游协议。
 */
public interface ProtocolAdapter {

    /** 一等公民协议枚举。 */
    Protocol protocol();

    /** 对应 {@code channels.protocol} 列的取值（规范小写）。 */
    default String id() {
        return protocol().id();
    }

    /** 是否作为对外标准入口协议（支持 {@code /v1/*} 入口解码、编码以及 Playground 入口调试）。 */
    default boolean supportsIngress() {
        return false;
    }

    /** 是否提供对话接口；只有决策接口的厂商返回 false，对话请求会跳过它的渠道。 */
    default boolean supportsChat() {
        return true;
    }

    /** 实际用来和上游对话的协议；上游原生支持多种入口协议时返回 {@code ingress}，请求就能原样直通。 */
    default ProtocolAdapter forIngress(ProtocolAdapter ingress) {
        return this;
    }

    /** 交给熔断规则判断的错误内容；某家的错误码与别家同名不同义时在这里改写，不影响返回给调用方的内容。 */
    default String breakerError(String body) {
        return body;
    }

    /** 协议默认请求路径（静态路径或模板路径）。 */
    String path();

    /**
     * 实际发往上游的相对请求路径（可含查询参数）。
     * 支持模型名位于 URL 路径、且流式与非流式端点不同的协议（如 Gemini GenerateContent）。
     */
    default String upstreamPath(String upstreamModel, boolean stream) {
        return path();
    }

    /** 调用方带的网关 API Key，没有则返回 null。 */
    String clientKey(HttpServletRequest request);

    /** 同协议直通或发往上游前调整请求体，比如要求流式响应返回用量。 */
    default void prepare(ObjectNode body, boolean stream) {}

    /**
     * 同协议直通时浅拷贝顶层字段（避免拷贝大体积图片字节，同时防止多渠道 failover 互相污染原请求体），
     * 替换上游模型名并执行 {@link #prepare(ObjectNode, boolean)}。
     */
    default ObjectNode preparePassthroughBody(ObjectNode originalBody, String upstreamModel, boolean stream) {
        ObjectNode copy = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> e : originalBody.properties()) {
            JsonNode val = "stream_options".equals(e.getKey()) && e.getValue().isObject()
                    ? e.getValue().deepCopy() : e.getValue();
            copy.set(e.getKey(), val);
        }
        for (String history : List.of("messages", "input")) {
            if (copy.has(history)) copy.set(history, ToolCallIds.stripSignatures(copy.get(history)));
        }
        copy.put("model", upstreamModel);
        prepare(copy, stream);
        return copy;
    }

    /** Playground 观测面板展示用的脱敏入口请求头（绝不含真实密钥）。 */
    default Map<String, String> sanitizedIngressHeaders(boolean stream) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Accept", stream ? "text/event-stream" : "application/json");
        headers.put("Authorization", "Bearer sk-****playground");
        return headers;
    }

    /** 按本协议标准入口线格式构造 Playground 调试请求体（默认复用 {@link #encodeRequest(CanonicalRequest)}）。 */
    default ObjectNode buildPlaygroundRequest(CanonicalRequest request, boolean enablePromptCaching) {
        return encodeRequest(request);
    }

    /** 从本协议非流式原始响应体提取厂商原生结束原因（提取不到返回 null）。 */
    default String extractNativeFinishReason(JsonNode responseNode) {
        return null;
    }

    /** 从本协议流式 SSE 单帧 JSON 提取厂商原生结束原因（提取不到返回 null）。 */
    default String extractNativeStreamFinishReason(JsonNode eventNode) {
        return null;
    }

    /** 将内部统一 {@link StopReason} 映射为本协议对外呈现的结束原因字符串。 */
    default String formatStopReason(StopReason stopReason) {
        return switch (stopReason == null ? StopReason.STOP : stopReason) {
            case LENGTH -> "length";
            case TOOL_CALLS -> "tool_calls";
            case CONTENT_FILTER -> "content_filter";
            default -> "stop";
        };
    }

    /** 后台「测试渠道」用的最小请求体：一句话、尽量少的输出。 */
    ObjectNode probeBody(String upstreamModel);

    /** 设置上游鉴权头，以及需要从调用方透传的请求头；{@code client} 为 null 表示后台发起的测试请求。 */
    void applyUpstreamHeaders(HttpRequest.Builder upstream, String upstreamKey, HttpServletRequest client);

    /**
     * 请求里能从第一轮起就标识一个会话的部分。前缀相同的请求会被路由到同一个渠道，
     * 这样上游的 prompt cache 才能命中。
     */
    String conversationPrefix(ObjectNode body);

    /** 从完整响应或一个流式事件里读取用量写入 {@code usage}；没有用量的节点直接忽略。 */
    void readUsage(JsonNode node, Usage usage);

    /** 上游「列出可用模型」的路径。 */
    default String modelsPath() {
        return "/v1/models";
    }

    /** 从「列出可用模型」的响应里取模型名；默认兼容 {"data":[{"id":"..."}]}。 */
    default List<String> parseModelIds(JsonNode body) {
        List<String> ids = new ArrayList<>();
        for (JsonNode m : body.path("data")) {
            String id = m.path("id").asString("");
            if (!id.isEmpty()) ids.add(id);
        }
        return ids;
    }

    /** 拉取上游模型列表返回非 2xx 时生成面向管理员的可读错误说明。 */
    default String formatUpstreamModelsError(int status, String responseSnippet) {
        return "upstream returned HTTP " + status + ": " + responseSnippet;
    }

    /** 按本协议格式生成的错误响应体。 */
    String errorBody(String type, String message);

    /** 把上游错误转成本协议的错误体：类型按 HTTP 状态给，上下文超长用客户端认得的写法，便于它自动压缩重试。 */
    default String upstreamErrorBody(int status, String message) {
        return errorBody(errorType(status), message);
    }

    static String errorType(int status) {
        return switch (status) {
            case 401 -> "authentication_error";
            case 403 -> "permission_error";
            case 404 -> "not_found_error";
            case 413 -> "request_too_large";
            case 429 -> "rate_limit_error";
            case 529 -> "overloaded_error";
            default -> status >= 500 ? "api_error" : "invalid_request_error";
        };
    }

    static boolean isContextOverflow(String message) {
        String m = message.toLowerCase(Locale.ROOT);
        return m.contains("context_length_exceeded") || m.contains("prompt is too long")
                || m.contains("maximum context length") || m.contains("exceeds the context window")
                || m.contains("input token count");
    }

    /** 流式响应已经开始后出错时，告诉调用方内容不完整的 SSE 帧。 */
    default String streamErrorFrame(String type, String message) {
        return "data: " + errorBody(type, message) + "\n\n";
    }

    /** 从本协议的上游错误响应体里提取简洁错误信息（用于跨协议错误转换）。 */
    default String extractErrorMessage(byte[] body) {
        if (body == null || body.length == 0) return "upstream returned an error";
        String text = new String(body, StandardCharsets.UTF_8).trim();
        return text.isEmpty() ? "upstream returned an error" : text;
    }

    // ---------- 网关内部统一 IR 双向适配 ----------

    /** 将入口请求 JSON 解码为网关内部统一请求模型。 */
    default CanonicalRequest decodeRequest(ObjectNode body, String upstreamModel, boolean stream) {
        throw new UnsupportedOperationException(id() + " does not support ingress request decoding");
    }

    /** 将网关内部统一请求模型编码为本协议的标准上游请求 JSON。 */
    ObjectNode encodeRequest(CanonicalRequest request);

    /** 将本协议的上游非流式响应 JSON 解码为网关内部统一响应模型。 */
    CanonicalResponse decodeResponse(JsonNode body, String externalModel);

    /** 将网关内部统一响应模型编码为入口协议的非流式响应 JSON。 */
    default ObjectNode encodeResponse(CanonicalResponse response) {
        throw new UnsupportedOperationException(id() + " does not support ingress response encoding");
    }

    /** 创建有状态的上游 SSE 流式解码器。 */
    StreamDecoder newStreamDecoder(String externalModel);

    /** 编码非流式响应；{@code tools} 是本次请求声明的工具，用来还原被改写过的工具形态。 */
    default ObjectNode encodeResponse(CanonicalResponse response, List<CanonicalTool> tools) {
        return encodeResponse(response);
    }

    /** 创建流式编码器；{@code tools} 含义同 {@link #encodeResponse(CanonicalResponse, List)}。 */
    default StreamEncoder newStreamEncoder(String externalModel, List<CanonicalTool> tools) {
        return newStreamEncoder(externalModel);
    }

    /** 创建有状态的入口 SSE 流式编码器。 */
    default StreamEncoder newStreamEncoder(String externalModel) {
        throw new UnsupportedOperationException(id() + " does not support ingress stream encoding");
    }

    static String bearerToken(HttpServletRequest request) {
        if (request == null) return null;
        String auth = request.getHeader("Authorization");
        return auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) ? auth.substring(7).trim() : null;
    }
}
