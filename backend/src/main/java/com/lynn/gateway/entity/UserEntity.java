package com.lynn.gateway.entity;

import com.lynn.gateway.domain.Account;
import com.lynn.gateway.domain.UserSummary;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.OffsetDateTime;

@Entity
@Table(name = "users")
public class UserEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String name;
    /** 只通过 {@code UserRepository.addBalance} 这条原子 SQL 修改。 */
    @Column(insertable = false, updatable = false)
    private BigDecimal balance;
    private BigDecimal groupRatio;
    @Column(insertable = false, updatable = false)
    private OffsetDateTime createdAt;

    protected UserEntity() {}

    public UserEntity(String name, BigDecimal groupRatio) {
        this.name = name;
        this.groupRatio = groupRatio;
    }

    public Long getId() { return id; }

    public void rename(String name) { this.name = name; }

    public void changeGroupRatio(BigDecimal groupRatio) { this.groupRatio = groupRatio; }

    public Account toAccount() {
        return new Account(id, balance, groupRatio);
    }

    public UserSummary toSummary() {
        return new UserSummary(id, name, balance, groupRatio, createdAt);
    }
}
