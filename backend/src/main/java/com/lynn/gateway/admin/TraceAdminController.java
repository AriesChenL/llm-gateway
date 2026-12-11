package com.lynn.gateway.admin;

import com.lynn.gateway.domain.ChannelModelStats;
import com.lynn.gateway.domain.RequestLog;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin")
public class TraceAdminController {
    private final TraceQueryService service;

    public TraceAdminController(TraceQueryService service) {
        this.service = service;
    }

    @GetMapping("/logs")
    public List<RequestLog> logs(@RequestParam(required = false) Long userId,
                                 @RequestParam(required = false) Long channelId,
                                 @RequestParam(required = false) String model,
                                 @RequestParam(required = false) OffsetDateTime before,
                                 @RequestParam(defaultValue = "50") int limit) {
        return service.find(userId, channelId, model, before, limit);
    }

    @GetMapping("/stats")
    public List<ChannelModelStats> stats(@RequestParam(defaultValue = "24") int hours) {
        return service.stats(hours);
    }
}
