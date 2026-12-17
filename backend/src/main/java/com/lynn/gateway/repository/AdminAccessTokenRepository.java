package com.lynn.gateway.repository;

import com.lynn.gateway.entity.AdminAccessTokenEntity;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AdminAccessTokenRepository extends JpaRepository<AdminAccessTokenEntity, Long> {
    Optional<AdminAccessTokenEntity> findByTokenHashAndEnabledTrue(String tokenHash);

    List<AdminAccessTokenEntity> findAllByOrderByIdDesc();

    @Modifying
    @Query("update AdminAccessTokenEntity t set t.lastUsedAt = :at where t.id = :id")
    int touchLastUsedAt(@Param("id") long id, @Param("at") OffsetDateTime at);
}
