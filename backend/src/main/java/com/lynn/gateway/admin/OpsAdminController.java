package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.AuditLogPage;
import com.lynn.gateway.admin.dto.ConfigImportRequest;
import com.lynn.gateway.admin.dto.ConfigImportResult;
import com.lynn.gateway.admin.dto.ConfigSnapshot;
import com.lynn.gateway.admin.dto.ResilienceMatrixView;
import com.lynn.gateway.audit.AdminAuditService;
import jakarta.validation.Valid;
import java.time.OffsetDateTime;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 运维中心接口：管理操作审计日志、脱敏配置快照导出/导入以及模型 × 渠道容灾矩阵。 */
@RestController
@RequestMapping("/admin/ops")
public class OpsAdminController {
    private final AdminAuditService audit;
    private final ConfigSnapshotService snapshots;
    private final ResilienceMatrixService matrix;

    public OpsAdminController(AdminAuditService audit, ConfigSnapshotService snapshots, ResilienceMatrixService matrix) {
        this.audit = audit;
        this.snapshots = snapshots;
        this.matrix = matrix;
    }

    @GetMapping("/audit-logs")
    public AuditLogPage auditLogs(
            @RequestParam(required = false) String resourceType,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return audit.query(resourceType, action, search, from, to, page, size);
    }

    @GetMapping("/config/export")
    public ConfigSnapshot exportConfig() {
        return snapshots.exportSnapshot();
    }

    @PostMapping("/config/import")
    public ConfigImportResult importConfig(@Valid @RequestBody ConfigImportRequest req) {
        return snapshots.importSnapshot(req);
    }

    @GetMapping("/matrix")
    public ResilienceMatrixView matrix() {
        return matrix.build();
    }
}
