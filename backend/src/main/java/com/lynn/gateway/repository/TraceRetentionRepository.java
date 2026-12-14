package com.lynn.gateway.repository;

import com.lynn.gateway.entity.TraceRetentionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TraceRetentionRepository extends JpaRepository<TraceRetentionEntity, Short> {}
