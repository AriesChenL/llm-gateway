package com.lynn.gateway.audit;

import com.lynn.gateway.admin.dto.AuditLogPage;
import com.lynn.gateway.admin.dto.AuditLogView;
import com.lynn.gateway.entity.AdminAuditLogEntity;
import com.lynn.gateway.repository.AdminAuditLogRepository;
import com.lynn.gateway.security.AdminAuthInterceptor;
import com.lynn.gateway.security.AdminPrincipal;
import com.lynn.gateway.upstream.ProxyConfig;
import jakarta.persistence.criteria.Predicate;
import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 管理员操作审计服务：
 * <ul>
 *   <li>将后台全部写操作与业务变更放在同一事务内落库，保证事务回滚时不会留下幽灵审计记录；</li>
 *   <li>写入前递归脱敏任意名为 {@code apiKey}、{@code secret}、{@code key}、{@code token}、{@code password} 的字段
 *       及含密码的代理地址，杜绝明文凭据进入审计表。</li>
 * </ul>
 */
@Service
public class AdminAuditService {
    /** 供脱离 Spring 容器运行的纯单元测试使用。 */
    public static final AdminAuditService NOOP = new AdminAuditService();

    private static final Set<String> SECRET_KEYS = Set.of(
            "apikey", "api_key", "secret", "key", "keyhash", "key_hash",
            "token", "tokenhash", "token_hash", "password", "passwd", "authorization", "signingsecret");
    private static final int MAX_PAGE_SIZE = 100;

    private final AdminAuditLogRepository repo;
    private final JsonMapper json;

    private AdminAuditService() {
        this.repo = null;
        this.json = null;
    }

    @Autowired
    public AdminAuditService(AdminAuditLogRepository repo, JsonMapper json) {
        this.repo = repo;
        this.json = json;
    }

    /** 记录一条管理审计事件（beforeState / afterState 会自动脱敏并序列化为 JSON）。 */
    public void record(String action, String resourceType, String resourceId,
                       String summary, Object beforeState, Object afterState) {
        if (repo == null || json == null) return;
        String beforeJson = serializeSanitized(beforeState);
        String afterJson = serializeSanitized(afterState);
        repo.save(new AdminAuditLogEntity(
                action,
                resourceType,
                resourceId,
                summary,
                beforeJson,
                afterJson,
                resolveClientIp(),
                resolveActorName()));
    }

    @Transactional(readOnly = true)
    public AuditLogPage query(String resourceType, String action, String search,
                              OffsetDateTime from, OffsetDateTime to, int page, int size) {
        if (repo == null) return new AuditLogPage(List.of(), 0, 1, 20);
        int safePage = Math.max(1, page);
        int safeSize = Math.clamp(size, 1, MAX_PAGE_SIZE);
        Specification<AdminAuditLogEntity> spec = (root, _, cb) -> {
            List<Predicate> ps = new ArrayList<>();
            if (resourceType != null && !resourceType.isBlank()) {
                ps.add(cb.equal(root.get("resourceType"), resourceType.trim()));
            }
            if (action != null && !action.isBlank()) {
                ps.add(cb.equal(root.get("action"), action.trim()));
            }
            if (from != null) {
                ps.add(cb.greaterThanOrEqualTo(root.get("createdAt"), from));
            }
            if (to != null) {
                ps.add(cb.lessThanOrEqualTo(root.get("createdAt"), to));
            }
            if (search != null && !search.isBlank()) {
                String like = "%" + search.trim().toLowerCase(Locale.ROOT) + "%";
                ps.add(cb.or(
                        cb.like(cb.lower(root.get("summary")), like),
                        cb.like(cb.lower(cb.coalesce(root.get("resourceId"), "")), like),
                        cb.like(cb.lower(cb.coalesce(root.get("actorName"), "")), like),
                        cb.like(cb.lower(root.get("action")), like)));
            }
            return cb.and(ps.toArray(Predicate[]::new));
        };
        Page<AdminAuditLogEntity> result = repo.findAll(
                spec, PageRequest.of(safePage - 1, safeSize, Sort.by(Sort.Direction.DESC, "createdAt", "id")));
        List<AuditLogView> items = result.getContent().stream().map(e -> toView(e, json)).toList();
        return new AuditLogPage(items, result.getTotalElements(), safePage, safeSize);
    }

    private static AuditLogView toView(AdminAuditLogEntity e, JsonMapper json) {
        return new AuditLogView(
                e.getId(),
                e.getCreatedAt(),
                e.getAction(),
                e.getResourceType(),
                e.getResourceId(),
                e.getSummary(),
                parseJson(e.getBeforeState(), json),
                parseJson(e.getAfterState(), json),
                e.getActorIp(),
                e.getActorName());
    }

    private static JsonNode parseJson(String raw, JsonMapper json) {
        if (raw == null || raw.isBlank() || json == null) return null;
        try {
            return json.readTree(raw);
        } catch (RuntimeException e) {
            return JsonNodeFactory.instance.stringNode(raw);
        }
    }

    private String serializeSanitized(Object value) {
        if (value == null || json == null) return null;
        JsonNode tree = value instanceof JsonNode n ? n : json.valueToTree(value);
        return json.writeValueAsString(sanitizeNode(tree));
    }

    static JsonNode sanitizeNode(JsonNode node) {
        if (node == null || node.isNull()) return JsonNodeFactory.instance.nullNode();
        if (node.isObject()) {
            ObjectNode out = JsonNodeFactory.instance.objectNode();
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                String k = e.getKey();
                String lower = k.toLowerCase(Locale.ROOT);
                JsonNode v = e.getValue();
                if (SECRET_KEYS.contains(lower)) {
                    out.put(k, v == null || v.isNull() || v.asString("").isBlank() ? "" : "***");
                } else if ("proxyurl".equals(lower) && v.isString()) {
                    out.put(k, ProxyConfig.mask(v.asString("")));
                } else {
                    out.set(k, sanitizeNode(v));
                }
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = JsonNodeFactory.instance.arrayNode();
            for (JsonNode child : node) {
                out.add(sanitizeNode(child));
            }
            return out;
        }
        return node;
    }

    private static String resolveClientIp() {
        var attrs = RequestContextHolder.getRequestAttributes();
        if (!(attrs instanceof ServletRequestAttributes sra)) return null;
        HttpServletRequest req = sra.getRequest();
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            return (comma > 0 ? xff.substring(0, comma) : xff).trim();
        }
        return req.getRemoteAddr();
    }

    private static String resolveActorName() {
        var attrs = RequestContextHolder.getRequestAttributes();
        if (!(attrs instanceof ServletRequestAttributes sra)) return null;
        Object attr = sra.getRequest().getAttribute(AdminAuthInterceptor.PRINCIPAL_ATTR);
        return attr instanceof AdminPrincipal p ? p.actorLabel() : null;
    }
}
