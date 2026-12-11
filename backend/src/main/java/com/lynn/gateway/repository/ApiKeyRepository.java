package com.lynn.gateway.repository;

import com.lynn.gateway.entity.ApiKeyEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ApiKeyRepository extends JpaRepository<ApiKeyEntity, Long> {

    Optional<ApiKeyEntity> findByKeyHashAndEnabledTrue(String keyHash);

    List<ApiKeyEntity> findByUserIdOrderById(long userId);
}
