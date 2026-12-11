package com.lynn.gateway.relay;

import com.lynn.gateway.common.Hashing;
import com.lynn.gateway.protocol.AnthropicMessagesAdapter;
import com.lynn.gateway.protocol.OpenAiChatAdapter;
import com.lynn.gateway.repository.ApiKeyRepository;
import com.lynn.gateway.repository.ChannelRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** 对外的转发入口；每个入口对应一个协议适配器，交给 {@link RelayService} 处理。 */
@RestController
public class RelayController {
    private final RelayService relay;
    private final OpenAiChatAdapter openai;
    private final AnthropicMessagesAdapter anthropic;
    private final ApiKeyRepository keys;
    private final ChannelRepository channels;

    public RelayController(RelayService relay, OpenAiChatAdapter openai, AnthropicMessagesAdapter anthropic,
                           ApiKeyRepository keys, ChannelRepository channels) {
        this.relay = relay;
        this.openai = openai;
        this.anthropic = anthropic;
        this.keys = keys;
        this.channels = channels;
    }

    @PostMapping("/v1/chat/completions")
    public void chatCompletions(HttpServletRequest req, HttpServletResponse res) throws IOException {
        relay.handle(openai, req, res);
    }

    @PostMapping("/v1/messages")
    public void messages(HttpServletRequest req, HttpServletResponse res) throws IOException {
        relay.handle(anthropic, req, res);
    }

    @GetMapping("/v1/models")
    public ResponseEntity<Object> models(HttpServletRequest req) {
        String key = openai.clientKey(req);
        if (key == null || keys.findByKeyHashAndEnabledTrue(Hashing.sha256Hex(key)).isEmpty()) {
            return ResponseEntity.status(401).body(Map.of("error",
                    Map.of("type", "authentication_error", "message", "invalid api key")));
        }
        return ResponseEntity.ok(Map.of("object", "list", "data", channels.findEnabledModelNames().stream()
                .map(m -> Map.of("id", m, "object", "model", "owned_by", "gateway")).toList()));
    }
}
