package com.lynn.gateway.repository;

import com.lynn.gateway.entity.RequestLogEntity;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.data.jpa.domain.Specification;

/** 查询 trace 用的可组合筛选条件；参数为 null 表示不筛选。 */
public final class RequestLogFilters {
    private RequestLogFilters() {}

    public static Specification<RequestLogEntity> traceId(UUID traceId) {
        return (root, _, cb) -> traceId == null ? null : cb.equal(root.get("traceId"), traceId);
    }

    public static Specification<RequestLogEntity> userId(Long userId) {
        return (root, _, cb) -> userId == null ? null : cb.equal(root.get("userId"), userId);
    }

    public static Specification<RequestLogEntity> channelId(Long channelId) {
        return (root, _, cb) -> channelId == null ? null : cb.equal(root.get("channelId"), channelId);
    }

    public static Specification<RequestLogEntity> model(String model) {
        return (root, _, cb) -> model == null || model.isBlank() ? null : cb.equal(root.get("model"), model);
    }

    public static Specification<RequestLogEntity> prefixHash(String prefixHash) {
        return (root, _, cb) -> prefixHash == null || prefixHash.isBlank()
                ? null : cb.equal(root.get("prefixHash"), prefixHash.trim());
    }

    public static Specification<RequestLogEntity> clientApp(String clientApp) {
        return (root, _, cb) -> {
            if (clientApp == null || clientApp.isBlank()) return null;
            String val = clientApp.trim();
            if ("未知客户端".equals(val)) return cb.isNull(root.get("clientApp"));
            return cb.equal(root.get("clientApp"), val);
        };
    }

    public static Specification<RequestLogEntity> sessionId(String sessionId) {
        return (root, _, cb) -> sessionId == null || sessionId.isBlank()
                ? null : cb.equal(root.get("sessionId"), sessionId.trim());
    }

    public static Specification<RequestLogEntity> apiKeyId(Long apiKeyId) {
        return (root, _, cb) -> apiKeyId == null ? null : cb.equal(root.get("apiKeyId"), apiKeyId);
    }

    /** status 为 ok（200）、error（非 200 或没有状态码），或者具体的状态码，比如 429。 */
    public static Specification<RequestLogEntity> status(String status) {
        return (root, _, cb) -> {
            if (status == null || status.isBlank()) return null;
            var code = root.<Integer>get("statusCode");
            return switch (status) {
                case "ok" -> cb.equal(code, 200);
                case "error" -> cb.or(cb.isNull(code), cb.notEqual(code, 200));
                default -> cb.equal(code, Integer.parseInt(status));
            };
        };
    }

    public static Specification<RequestLogEntity> createdFrom(OffsetDateTime from) {
        return (root, _, cb) -> from == null ? null : cb.greaterThanOrEqualTo(root.get("createdAt"), from);
    }

    public static Specification<RequestLogEntity> createdBefore(OffsetDateTime before) {
        return (root, _, cb) -> before == null ? null : cb.lessThan(root.get("createdAt"), before);
    }
}
