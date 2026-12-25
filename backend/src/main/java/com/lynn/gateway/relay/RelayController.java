package com.lynn.gateway.relay;

import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.protocol.AnthropicMessagesAdapter;
import com.lynn.gateway.protocol.OpenAiChatAdapter;
import com.lynn.gateway.protocol.OpenAiResponsesAdapter;
import com.lynn.gateway.protocol.endpoint.RelayOperation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** 对外的转发入口；每个入口对应一个协议适配器，交给 {@link RelayService} 处理。 */
@RestController
public class RelayController {
    private final RelayService relay;
    private final OpenAiChatAdapter openai;
    private final OpenAiResponsesAdapter openaiResponses;
    private final AnthropicMessagesAdapter anthropic;
    private final RelayCatalog catalog;
    private final TokenCounter tokenCounter;

    public RelayController(RelayService relay, OpenAiChatAdapter openai, OpenAiResponsesAdapter openaiResponses,
                           AnthropicMessagesAdapter anthropic, RelayCatalog catalog, TokenCounter tokenCounter) {
        this.relay = relay;
        this.openai = openai;
        this.openaiResponses = openaiResponses;
        this.anthropic = anthropic;
        this.catalog = catalog;
        this.tokenCounter = tokenCounter;
    }

    @PostMapping("/v1/chat/completions")
    public void chatCompletions(HttpServletRequest req, HttpServletResponse res) throws IOException {
        relay.handle(openai, req, res);
    }

    @PostMapping("/v1/responses")
    public void responses(HttpServletRequest req, HttpServletResponse res) throws IOException {
        relay.handle(openaiResponses, req, res);
    }

    @PostMapping("/v1/messages")
    public void messages(HttpServletRequest req, HttpServletResponse res) throws IOException {
        relay.handle(anthropic, req, res);
    }

    @PostMapping("/v1/embeddings")
    public void embeddings(HttpServletRequest req, HttpServletResponse res) throws IOException {
        relay.handle(openai, RelayOperation.EMBEDDING, req, res);
    }

    /** 决策模型入口；{@code /v1/systemone} 是 TypeSafe SDK 固定使用的路径，两者请求与响应格式相同。 */
    @PostMapping({"/v1/decisions", "/v1/systemone"})
    public void decisions(HttpServletRequest req, HttpServletResponse res) throws IOException {
        relay.handle(openai, RelayOperation.DECISION, req, res);
    }

    @PostMapping("/v1/messages/count_tokens")
    public void countTokens(HttpServletRequest req, HttpServletResponse res) throws IOException {
        tokenCounter.count(req, res);
    }

    /**
     * 返回当前 API Key 可访问的已启用模型；绝不因余额/预算耗尽而拦截元信息查询。
     * 响应同时满足 OpenAI 与 Anthropic 两种列表格式，两家 SDK 都能直接解析。
     */
    @GetMapping("/v1/models")
    public ResponseEntity<Object> models(HttpServletRequest req) {
        return withKey(req, apiKey -> {
            List<Map<String, Object>> data = visibleModels(apiKey);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("object", "list");
            body.put("data", data);
            body.put("has_more", false);
            body.put("first_id", data.isEmpty() ? null : data.getFirst().get("id"));
            body.put("last_id", data.isEmpty() ? null : data.getLast().get("id"));
            return ResponseEntity.ok(body);
        });
    }

    /** 模型名可能带斜杠，所以匹配剩余的整段路径。 */
    @GetMapping("/v1/models/{*id}")
    public ResponseEntity<Object> model(@PathVariable String id, HttpServletRequest req) {
        String wanted = id.substring(1);
        return withKey(req, apiKey -> visibleModels(apiKey).stream().filter(m -> wanted.equals(m.get("id"))).findFirst()
                .<ResponseEntity<Object>>map(ResponseEntity::ok)
                .orElseGet(() -> error(404, "not_found_error", "model " + wanted + " does not exist")));
    }

    private ResponseEntity<Object> withKey(HttpServletRequest req, Function<ApiKey, ResponseEntity<Object>> action) {
        String key = anthropic.clientKey(req); // x-api-key 与 Bearer 两种写法都认
        Optional<ApiKey> apiKey = key == null ? Optional.empty() : catalog.apiKey(Hashing.sha256Hex(key));
        if (apiKey.isEmpty()) return error(401, "authentication_error", "invalid api key");
        if (apiKey.get().isExpired(Instant.now())) return error(401, "authentication_error", "api key has expired");
        return action.apply(apiKey.get());
    }

    private List<Map<String, Object>> visibleModels(ApiKey apiKey) {
        return catalog.enabledModelNames().stream().filter(apiKey::isModelAllowed)
                .map(m -> Map.<String, Object>of("id", m, "object", "model", "type", "model", "owned_by", "gateway",
                        "display_name", m, "created", 0, "created_at", "1970-01-01T00:00:00Z")).toList();
    }

    private static ResponseEntity<Object> error(int status, String type, String message) {
        return ResponseEntity.status(status).body(Map.of("type", "error", "error", Map.of("type", type, "message", message)));
    }
}
