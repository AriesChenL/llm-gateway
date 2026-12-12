package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.PlaygroundChatRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理端模型调试台（Playground）接口：挂在 {@code /admin/**} 下复用现有管理员 Token 鉴权，
 * 支持流式（SSE）与非流式多轮对话调试、全链路请求/响应观测及 Prompt Caching 明细查看。
 */
@RestController
@RequestMapping("/admin/playground")
public class AdminPlaygroundController {
    private final PlaygroundService service;

    public AdminPlaygroundController(PlaygroundService service) {
        this.service = service;
    }

    @PostMapping("/chat")
    public void chat(@RequestBody PlaygroundChatRequest req, HttpServletResponse res) throws IOException {
        service.chat(req, res);
    }
}
