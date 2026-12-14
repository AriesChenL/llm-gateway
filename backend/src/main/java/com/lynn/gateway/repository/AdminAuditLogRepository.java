package com.lynn.gateway.repository;

import com.lynn.gateway.entity.AdminAuditLogEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

public interface AdminAuditLogRepository extends JpaRepository<AdminAuditLogEntity, Long>,
        JpaSpecificationExecutor<AdminAuditLogEntity> {
}
