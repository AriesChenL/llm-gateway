package com.lynn.gateway.repository;

import com.lynn.gateway.entity.ChannelEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ChannelRepository extends JpaRepository<ChannelEntity, Long> {

    /** 用原生 SQL：判断模型是否在 text[] 列里要用 Postgres 的 {@code = any()}，能走 GIN 索引。 */
    @Query(value = "select * from channels where enabled and protocol = :protocol and :model = any(models)",
            nativeQuery = true)
    List<ChannelEntity> findServing(@Param("protocol") String protocol, @Param("model") String model);

    List<ChannelEntity> findAllByOrderByPriorityDescIdAsc();

    @Query(value = "select distinct unnest(models) m from channels where enabled order by m", nativeQuery = true)
    List<String> findEnabledModelNames();
}
