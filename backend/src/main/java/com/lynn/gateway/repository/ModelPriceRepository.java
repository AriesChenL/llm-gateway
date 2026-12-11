package com.lynn.gateway.repository;

import com.lynn.gateway.entity.ModelPriceEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ModelPriceRepository extends JpaRepository<ModelPriceEntity, String> {

    List<ModelPriceEntity> findAllByOrderByNameAsc();
}
