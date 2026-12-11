package com.lynn.gateway.repository;

import com.lynn.gateway.entity.BreakerRuleEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BreakerRuleRepository extends JpaRepository<BreakerRuleEntity, Long> {

    List<BreakerRuleEntity> findAllByOrderByIdAsc();
}
