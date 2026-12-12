package com.lynn.gateway.billing;

import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Account;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.entity.RequestLogEntity;
import com.lynn.gateway.entity.UserEntity;
import com.lynn.gateway.repository.RequestLogRepository;
import com.lynn.gateway.repository.UserRepository;
import java.math.BigDecimal;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 先用后扣：请求发往上游之前调用 {@link #authorize}，请求结束后调用 {@link #settle}。
 * 并发请求可能把余额扣到略低于 0，之后的请求会被拒绝。
 */
@Service
public class BillingService {
    private final UserRepository users;
    private final RelayCatalog catalog;
    private final RequestLogRepository logs;
    private final PricingPolicy pricing;

    public BillingService(UserRepository users, RelayCatalog catalog, RequestLogRepository logs,
                          PricingPolicy pricing) {
        this.users = users;
        this.catalog = catalog;
        this.logs = logs;
        this.pricing = pricing;
    }

    /** @throws GatewayException 模型没配价格时为 503，余额用完时为 402 */
    public Quote authorize(long userId, String model) {
        ModelPrice price = catalog.price(model).orElseThrow(() ->
                new GatewayException(503, "model_not_available", "model " + model + " has no price configured"));
        Account account = users.findById(userId).map(UserEntity::toAccount).orElseThrow(() ->
                new GatewayException(401, "authentication_error", "user not found"));
        if (account.balance().signum() <= 0) {
            throw new GatewayException(402, "insufficient_quota", "insufficient balance");
        }
        return new Quote(account, price);
    }

    public BigDecimal cost(Quote quote, Usage usage) {
        return cost(quote, usage, Instant.now());
    }

    public BigDecimal cost(Quote quote, Usage usage, Instant timestamp) {
        return pricing.cost(quote.price(), quote.account().groupRatio(), usage, timestamp);
    }

    /** 扣费和写 trace 在同一个事务里，余额和日志始终对得上。 */
    @Transactional
    public void settle(RequestLog log) {
        if (log.cost().signum() > 0) users.addBalance(log.userId(), log.cost().negate());
        logs.save(RequestLogEntity.of(log));
    }
}
