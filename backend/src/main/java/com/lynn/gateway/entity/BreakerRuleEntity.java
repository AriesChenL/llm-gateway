package com.lynn.gateway.entity;

import com.lynn.gateway.breaker.BreakerSettings;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 后台添加的熔断规则，见 {@link BreakerSettings.CustomRule}。 */
@Entity
@Table(name = "breaker_rules")
public class BreakerRuleEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String name;
    @JdbcTypeCode(SqlTypes.ARRAY)
    private Integer[] statusCodes;
    private String keyword;
    private int openSeconds;
    private boolean enabled;
    @Column(insertable = false, updatable = false)
    private OffsetDateTime createdAt;

    protected BreakerRuleEntity() {}

    public BreakerRuleEntity(String name, Set<Integer> statusCodes, String keyword, Duration openFor, boolean enabled) {
        update(name, statusCodes, keyword, openFor, enabled);
    }

    public Long getId() { return id; }

    public void update(String name, Set<Integer> statusCodes, String keyword, Duration openFor, boolean enabled) {
        this.name = name;
        this.statusCodes = statusCodes.stream().sorted().toArray(Integer[]::new);
        this.keyword = keyword;
        this.openSeconds = Math.toIntExact(openFor.toSeconds());
        this.enabled = enabled;
    }

    public BreakerSettings.CustomRule toRule() {
        return new BreakerSettings.CustomRule(id, name, Arrays.stream(statusCodes).collect(Collectors.toSet()), keyword,
                Duration.ofSeconds(openSeconds), enabled);
    }
}
