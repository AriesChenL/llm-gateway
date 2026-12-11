package com.lynn.gateway.admin;

import com.lynn.gateway.domain.BreakdownRow;
import com.lynn.gateway.domain.ChannelModelStats;
import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.domain.SeriesPoint;
import com.lynn.gateway.domain.StatsSummary;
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
    private final AnalyticsService analytics;

    public TraceAdminController(TraceQueryService service, AnalyticsService analytics) {
        this.service = service;
        this.analytics = analytics;
    }

    /** {@code traceId} 对应每个转发响应里的 x-trace-id 头；所有条件可以组合使用。 */
    @GetMapping("/logs")
    public List<RequestLog> logs(@RequestParam(required = false) UUID traceId,
                                 @RequestParam(required = false) Long userId,
                                 @RequestParam(required = false) Long apiKeyId,
                                 @RequestParam(required = false) Long channelId,
                                 @RequestParam(required = false) String model,
                                 @RequestParam(required = false) String status,
                                 @RequestParam(required = false) OffsetDateTime from,
                                 @RequestParam(required = false) OffsetDateTime to,
                                 @RequestParam(required = false) OffsetDateTime before,
                                 @RequestParam(defaultValue = "50") int limit) {
        return service.find(new LogFilter(traceId, userId, apiKeyId, channelId, model, status, from, to, before), limit);
    }

    @GetMapping("/stats")
    public List<ChannelModelStats> stats(@RequestParam(defaultValue = "24") int hours) {
        return service.stats(hours);
    }

    /** 趋势图数据：按 hour 或 day 分桶，桶按 zone（浏览器时区）切分，可按维度拆分。 */
    @GetMapping("/stats/series")
    public List<SeriesPoint> series(@RequestParam(defaultValue = "24") int hours,
                                    @RequestParam(defaultValue = "hour") String bucket,
                                    @RequestParam(defaultValue = "UTC") String zone,
                                    @RequestParam(defaultValue = "none") String groupBy) {
        return analytics.series(hours, bucket, zone, groupBy);
    }

    /** 汇总数字和环比：当前时间段对比紧挨着的上一个同等时间段。 */
    @GetMapping("/stats/summary")
    public StatsSummary summary(@RequestParam(defaultValue = "24") int hours) {
        return analytics.summary(hours);
    }

    /** 排行：按维度汇总，花费高的在前。 */
    @GetMapping("/stats/breakdown")
    public List<BreakdownRow> breakdown(@RequestParam(defaultValue = "24") int hours,
                                        @RequestParam String groupBy,
                                        @RequestParam(defaultValue = "10") int limit) {
        return analytics.breakdown(hours, groupBy, limit);
    }
}
