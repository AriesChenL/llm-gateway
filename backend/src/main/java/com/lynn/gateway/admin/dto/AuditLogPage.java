package com.lynn.gateway.admin.dto;

import java.util.List;

public record AuditLogPage(
        List<AuditLogView> items,
        long total,
        int page,
        int size
) {}
