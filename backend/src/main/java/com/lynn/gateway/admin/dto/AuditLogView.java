package com.lynn.gateway.admin.dto;

import java.time.OffsetDateTime;
import tools.jackson.databind.JsonNode;

public record AuditLogView(
        long id,
        OffsetDateTime createdAt,
        String action,
        String resourceType,
        String resourceId,
        String summary,
        JsonNode beforeState,
        JsonNode afterState,
        String actorIp,
        String actorName
) {
    public AuditLogView(long id, OffsetDateTime createdAt, String action, String resourceType,
                        String resourceId, String summary, JsonNode beforeState, JsonNode afterState,
                        String actorIp) {
        this(id, createdAt, action, resourceType, resourceId, summary, beforeState, afterState, actorIp, null);
    }
}
