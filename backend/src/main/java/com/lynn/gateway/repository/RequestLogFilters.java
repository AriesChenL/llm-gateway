package com.lynn.gateway.repository;

import com.lynn.gateway.entity.RequestLogEntity;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.data.jpa.domain.Specification;

/** 查询 trace 用的可组合筛选条件；参数为 null 表示不筛选。 */
public final class RequestLogFilters {
    private RequestLogFilters() {}

    public static Specification<RequestLogEntity> traceId(UUID traceId) {
        return (root, q, cb) -> traceId == null ? null : cb.equal(root.get("traceId"), traceId);
    }

    public static Specification<RequestLogEntity> userId(Long userId) {
        return (root, q, cb) -> userId == null ? null : cb.equal(root.get("userId"), userId);
    }

    public static Specification<RequestLogEntity> channelId(Long channelId) {
        return (root, q, cb) -> channelId == null ? null : cb.equal(root.get("channelId"), channelId);
    }

    public static Specification<RequestLogEntity> model(String model) {
        return (root, q, cb) -> model == null || model.isBlank() ? null : cb.equal(root.get("model"), model);
    }

    public static Specification<RequestLogEntity> createdBefore(OffsetDateTime before) {
        return (root, q, cb) -> before == null ? null : cb.lessThan(root.get("createdAt"), before);
    }
}
