package com.lynn.gateway.admin;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.BreakdownRow;
import com.lynn.gateway.domain.SeriesPoint;
import com.lynn.gateway.domain.StatsGroup;
import com.lynn.gateway.domain.StatsSummary;
import com.lynn.gateway.repository.AnalyticsRepository;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 看板的趋势和排行；校验所有会进入 SQL 的参数。 */
@Service
public class AnalyticsService {
    static final int MAX_HOURS = 24 * 90;

    private final AnalyticsRepository analytics;

    public AnalyticsService(AnalyticsRepository analytics) {
        this.analytics = analytics;
    }

    @Transactional(readOnly = true)
    public List<SeriesPoint> series(int hours, String bucket, String zone, String groupBy) {
        if (!bucket.equals("hour") && !bucket.equals("day")) throw GatewayException.badRequest("bucket must be hour or day");
        return analytics.series(Math.clamp(hours, 1, MAX_HOURS), bucket, zone(zone), group(groupBy));
    }

    @Transactional(readOnly = true)
    public List<BreakdownRow> breakdown(int hours, String groupBy, int limit) {
        StatsGroup group = group(groupBy);
        if (group == StatsGroup.NONE) throw GatewayException.badRequest("groupBy is required for a breakdown");
        return analytics.breakdown(Math.clamp(hours, 1, MAX_HOURS), group, Math.clamp(limit, 1, 100));
    }

    @Transactional(readOnly = true)
    public StatsSummary summary(int hours) {
        return analytics.summary(Math.clamp(hours, 1, MAX_HOURS));
    }

    private static String zone(String zone) {
        try {
            return ZoneId.of(zone).getId();
        } catch (DateTimeException e) {
            throw GatewayException.badRequest("unknown time zone " + zone);
        }
    }

    /** 接受 none、model、channel、apiKey、user、client。 */
    private static StatsGroup group(String groupBy) {
        return switch (groupBy == null ? "none" : groupBy.toLowerCase(Locale.ROOT)) {
            case "none" -> StatsGroup.NONE;
            case "model" -> StatsGroup.MODEL;
            case "channel" -> StatsGroup.CHANNEL;
            case "apikey" -> StatsGroup.API_KEY;
            case "user" -> StatsGroup.USER;
            case "client" -> StatsGroup.CLIENT;
            default -> throw GatewayException.badRequest("groupBy must be none, model, channel, apiKey, user or client");
        };
    }
}
