package com.lynn.gateway.repository;

import com.lynn.gateway.entity.ModelEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ModelRepository extends JpaRepository<ModelEntity, String> {

    List<ModelEntity> findAllByOrderByNameAsc();

    /** 别名属于哪个对外模型。 */
    @Query(value = "select model from model_aliases where alias = :alias", nativeQuery = true)
    Optional<String> findModelByAlias(@Param("alias") String alias);
}
