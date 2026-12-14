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
        String actorIp
) {}
