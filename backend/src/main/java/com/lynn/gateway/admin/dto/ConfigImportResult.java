package com.lynn.gateway.admin.dto;

import java.util.List;

public record ConfigImportResult(
        boolean dryRun,
        String mode,
        int modelsCreated,
        int modelsUpdated,
        int modelsSkipped,
        boolean breakerSettingsUpdated,
        int breakerRulesCreated,
        int breakerRulesUpdated,
        int breakerRulesSkipped,
        int channelsUpdated,
        int channelsSkipped,
        int alertWebhooksCreated,
        int alertWebhooksUpdated,
        int alertWebhooksSkipped,
        boolean traceRetentionUpdated,
        List<String> warnings
) {}
