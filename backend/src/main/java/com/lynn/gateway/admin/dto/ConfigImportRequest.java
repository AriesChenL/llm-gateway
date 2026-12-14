package com.lynn.gateway.admin.dto;

import jakarta.validation.constraints.NotNull;

public record ConfigImportRequest(
        String mode,
        boolean dryRun,
        @NotNull ConfigSnapshot snapshot
) {}
