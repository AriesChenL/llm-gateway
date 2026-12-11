package com.lynn.gateway.repository;

import com.lynn.gateway.entity.BreakerSettingsEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BreakerSettingsRepository extends JpaRepository<BreakerSettingsEntity, Integer> {}
