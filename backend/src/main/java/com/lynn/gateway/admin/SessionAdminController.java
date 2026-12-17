package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.SessionDetailView;
import com.lynn.gateway.domain.SessionPage;
import com.lynn.gateway.domain.TraceHeaderSettings;
import java.time.OffsetDateTime;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** ReAct Agent 会话归类列表、时间轴回溯与自定义 Header 提取配置接口。 */
@RestController
@RequestMapping("/admin/sessions")
public class SessionAdminController {
    private final SessionAdminService service;

    public SessionAdminController(SessionAdminService service) {
        this.service = service;
    }

    @GetMapping
    public SessionPage list(@RequestParam(required = false) String search,
                            @RequestParam(required = false) Long userId,
                            @RequestParam(required = false) Long apiKeyId,
                            @RequestParam(required = false) String model,
                            @RequestParam(required = false) String tagKey,
                            @RequestParam(required = false) String tagValue,
                            @RequestParam(required = false) OffsetDateTime from,
                            @RequestParam(required = false) OffsetDateTime to,
                            @RequestParam(defaultValue = "1") int page,
                            @RequestParam(defaultValue = "20") int size) {
        return service.list(search, userId, apiKeyId, model, tagKey, tagValue, from, to, page, size);
    }

    /** sessionId 可能包含斜杠或特殊字符，放查询参数而非路径段。 */
    @GetMapping("/detail")
    public SessionDetailView detail(@RequestParam String sessionId) {
        return service.detail(sessionId);
    }

    @GetMapping("/settings")
    public TraceHeaderSettings settings() {
        return service.settings();
    }

    @PutMapping("/settings")
    public TraceHeaderSettings updateSettings(@RequestBody TraceHeaderSettings req) {
        return service.updateSettings(req);
    }
}
