package com.lynn.gateway.repository;

import com.lynn.gateway.entity.UserEntity;
import java.math.BigDecimal;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface UserRepository extends JpaRepository<UserEntity, Long> {

    /** 在数据库里原子更新，并发的扣费和充值不会互相覆盖。 */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = "update users set balance = balance + :delta where id = :id", nativeQuery = true)
    int addBalance(@Param("id") long id, @Param("delta") BigDecimal delta);
}
