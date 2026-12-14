package com.lynn.gateway.repository;

import com.lynn.gateway.entity.AlertWebhookEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AlertWebhookRepository extends JpaRepository<AlertWebhookEntity, Long> {
    List<AlertWebhookEntity> findAllByOrderByIdDesc();

    List<AlertWebhookEntity> findByEnabledTrue();
}
