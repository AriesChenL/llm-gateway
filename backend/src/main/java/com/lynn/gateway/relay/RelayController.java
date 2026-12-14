package com.lynn.gateway.relay;

import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.protocol.AnthropicMessagesAdapter;
import com.lynn.gateway.protocol.OpenAiChatAdapter;
import com.lynn.gateway.protocol.OpenAiResponsesAdapter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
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

    public RelayController(RelayService relay, OpenAiChatAdapter openai, OpenAiResponsesAdapter openaiResponses,
                           AnthropicMessagesAdapter anthropic, RelayCatalog catalog) {
        this.relay = relay;
        this.openai = openai;
        this.openaiResponses = openaiResponses;
        this.anthropic = anthropic;
        this.catalog = catalog;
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
        relay.handleEmbedding(openai, req, res);
    }

    /** 返回当前 API Key 可访问的已启用模型；绝不因余额/预算耗尽而拦截元信息查询。 */
    @GetMapping("/v1/models")
    public ResponseEntity<Object> models(HttpServletRequest req) {
        String key = openai.clientKey(req);
        Optional<ApiKey> apiKeyOpt = key == null ? Optional.empty() : catalog.apiKey(Hashing.sha256Hex(key));
        if (apiKeyOpt.isEmpty() || apiKeyOpt.get().isExpired(Instant.now())) {
            String msg = apiKeyOpt.isPresent() ? "api key has expired" : "invalid api key";
            return ResponseEntity.status(401).body(Map.of("error",
                    Map.of("type", "authentication_error", "message", msg)));
        }
        ApiKey apiKey = apiKeyOpt.get();
        return ResponseEntity.ok(Map.of("object", "list", "data", catalog.enabledModelNames().stream()
                .filter(apiKey::isModelAllowed)
                .map(m -> Map.of("id", m, "object", "model", "owned_by", "gateway")).toList()));
    }
}
