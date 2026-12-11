package com.lynn.gateway.repository;

import com.lynn.gateway.entity.ChannelEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ChannelRepository extends JpaRepository<ChannelEntity, Long> {

    /** 某协议下提供某个对外模型的已启用渠道。 */
    @Query(value = """
            select c.* from channels c join channel_models cm on cm.channel_id = c.id
            where c.enabled and c.protocol = :protocol and cm.model = :model""", nativeQuery = true)
    List<ChannelEntity> findServing(@Param("protocol") String protocol, @Param("model") String model);

    List<ChannelEntity> findAllByOrderByPriorityDescIdAsc();

    /** 至少有一个已启用渠道提供的对外模型。 */
    @Query(value = """
            select distinct cm.model from channel_models cm join channels c on c.id = cm.channel_id
            where c.enabled order by 1""", nativeQuery = true)
    List<String> findEnabledModelNames();
}
