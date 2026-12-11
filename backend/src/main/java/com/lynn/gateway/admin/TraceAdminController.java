package com.lynn.gateway.admin;

import com.lynn.gateway.domain.ChannelModelStats;
import com.lynn.gateway.domain.RequestLog;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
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

    /** {@code traceId} 对应每个转发响应里的 x-trace-id 头，可以和其他条件一起用。 */
    @GetMapping("/logs")
    public List<RequestLog> logs(@RequestParam(required = false) UUID traceId,
                                 @RequestParam(required = false) Long userId,
                                 @RequestParam(required = false) Long channelId,
                                 @RequestParam(required = false) String model,
                                 @RequestParam(required = false) OffsetDateTime before,
                                 @RequestParam(defaultValue = "50") int limit) {
        return service.find(traceId, userId, channelId, model, before, limit);
    }

    @GetMapping("/stats")
    public List<ChannelModelStats> stats(@RequestParam(defaultValue = "24") int hours) {
        return service.stats(hours);
    }
}
