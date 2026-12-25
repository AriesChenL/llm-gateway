package com.lynn.gateway.billing;

import com.lynn.gateway.alert.AlertEvent;
import com.lynn.gateway.alert.AlertEventType;
import com.lynn.gateway.alert.AlertPublisher;
import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Account;
import com.lynn.gateway.domain.ApiKey;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.repository.UserRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

/**
 * 请求发往上游之前调用 {@link #authorize} 占用预计花费，结束后按实际用量 {@link #submitSettlement} 并 {@link #release}。
 * 单次请求实际花费超过预估时余额会略低于 0，之后的请求会被拒绝；全零单价的免费模型豁免余额与 Key 预算拦截。
 */
@Service
public class BillingService {
    private static final BigDecimal BUDGET_WARN_RATIO = new BigDecimal("0.8");

    private final UserRepository users;
    private final AccountCache accountCache;
    private final RelayCatalog catalog;
    private final KeySpendLedger ledger;
    private final PricingPolicy pricing;
    private final AlertPublisher alerts;
    private final BillingSettlementQueue settlementQueue;
    private final SpendReservations reservations;

    /** 鉴权与配额结果；若触发 Key 预算超限降级，{@code downgradedModel} 为目标模型名。 */
    public record Authorization(Quote quote, String downgradedModel, Hold hold) {}

    /** 在途请求占用的预计花费，请求结束后必须 {@link #release}；免费模型为 null。 */
    public record Hold(String userOwner, String keyOwner, BigDecimal amount) {}

    public BillingService(AccountCache accountCache, RelayCatalog catalog, UserRepository users,
                          KeySpendLedger ledger, PricingPolicy pricing, AlertPublisher alerts,
                          BillingSettlementQueue settlementQueue, SpendReservations reservations) {
        this.accountCache = accountCache;
        this.catalog = catalog;
        this.users = users;
        this.ledger = ledger;
        this.pricing = pricing;
        this.alerts = alerts;
        this.settlementQueue = settlementQueue;
        this.reservations = reservations;
    }

    /**
     * 校验模型价格、用户余额与 API Key 周期预算：
     * <ul>
     *   <li>免费模型（单价全为 0）直接放行，避免余额或预算用尽时误伤免费层</li>
     *   <li>API Key 周期预算用尽时，若配置了 {@code budgetFallbackModel} 且已定价，自动降级并按降级模型报价</li>
     *   <li>通过后按 {@code expected} 占用预计花费；在途请求已占满余额或预算时返回 429，稍后可重试</li>
     * </ul>
     */
    public Authorization authorize(ApiKey apiKey, String model, Usage expected, Instant now) {
        ModelPrice price = catalog.price(model).orElseThrow(() ->
                new GatewayException(503, "model_not_available", "model " + model + " has no price configured"));
        Account account = accountCache.find(apiKey.userId()).orElseThrow(() ->
                new GatewayException(401, "authentication_error", "user not found"));
        if (price.isFree()) {
            return new Authorization(new Quote(account, price), null, null);
        }
        if (account.balance().signum() <= 0) {
            throw new GatewayException(402, "insufficient_quota", "insufficient balance");
        }
        if (!apiKey.hasBudget()) {
            return new Authorization(new Quote(account, price), null, hold(apiKey, account, price, null, expected, now));
        }
        BigDecimal spent = spentInPeriod(apiKey, now);
        if (spent.compareTo(apiKey.budgetUsd()) < 0) {
            return new Authorization(new Quote(account, price), null,
                    hold(apiKey, account, price, apiKey.budgetUsd().subtract(spent), expected, now));
        }
        String fallback = apiKey.budgetFallbackModel();
        if (fallback != null && !fallback.isBlank() && !fallback.equals(model)) {
            Optional<ModelPrice> fbPrice = catalog.price(fallback);
            if (fbPrice.isPresent()) {
                publishKeyBudgetAlert(AlertEventType.KEY_BUDGET_EXCEEDED, apiKey, spent,
                        "预算已用尽，已自动降级到模型 " + fallback);
                return new Authorization(new Quote(account, fbPrice.get()), fallback,
                        hold(apiKey, account, fbPrice.get(), null, expected, now));
            }
        }
        publishKeyBudgetAlert(AlertEventType.KEY_BUDGET_EXCEEDED, apiKey, spent,
                "预算已用尽，本次调用已被拦截（HTTP 402）");
        throw new GatewayException(402, "insufficient_quota",
                "API key " + apiKey.effectiveBudgetPeriod().code() + " budget of $"
                        + apiKey.budgetUsd().stripTrailingZeros().toPlainString() + " exceeded");
    }

    /** 免费模型准备降级到付费模型时复核：授权阶段没有检查过余额与预算。 */
    public boolean canSpend(ApiKey apiKey, Instant now) {
        return accountCache.find(apiKey.userId()).filter(a -> a.balance().signum() > 0).isPresent()
                && (!apiKey.hasBudget() || spentInPeriod(apiKey, now).compareTo(apiKey.budgetUsd()) < 0);
    }

    private BigDecimal spentInPeriod(ApiKey apiKey, Instant now) {
        OffsetDateTime start = apiKey.effectiveBudgetPeriod().periodStart(now);
        return ledger.spentSince(apiKey.id(), start == null ? null : start.toLocalDate());
    }

    private Hold hold(ApiKey apiKey, Account account, ModelPrice price, BigDecimal budgetLeft, Usage expected, Instant now) {
        Hold hold = new Hold("user:" + apiKey.userId(), budgetLeft == null ? null : "key:" + apiKey.id(),
                pricing.cost(price, BigDecimal.ONE, expected, now));
        if (!reservations.tryHold(hold.userOwner(), hold.amount(), account.balance())) {
            throw reservedByInFlight("balance");
        }
        if (hold.keyOwner() != null && !reservations.tryHold(hold.keyOwner(), hold.amount(), budgetLeft)) {
            reservations.release(hold.userOwner(), hold.amount());
            throw reservedByInFlight("API key budget");
        }
        return hold;
    }

    private static GatewayException reservedByInFlight(String what) {
        return new GatewayException(429, "rate_limit_error",
                "remaining " + what + " is reserved by requests in progress, retry shortly").retryAfter(Duration.ofSeconds(2));
    }

    public void release(Hold hold) {
        if (hold == null) return;
        reservations.release(hold.userOwner(), hold.amount());
        if (hold.keyOwner() != null) reservations.release(hold.keyOwner(), hold.amount());
    }

    public BigDecimal cost(Quote quote, Usage usage, BigDecimal channelMultiplier, Instant timestamp) {
        BigDecimal multiplier = channelMultiplier == null ? BigDecimal.ONE : channelMultiplier;
        return pricing.cost(quote.price(), multiplier, usage, timestamp);
    }

    /**
     * 高并发热路径结算入口：异步批量模式下先返回 HTTP 响应，由后台合并同用户扣费并批量写入 {@code request_logs}，
     * 同步模式下立即在当前线程完成落库与预警检查。
     */
    public void submitSettlement(long userId, BigDecimal cost, ApiKey apiKey, Instant startedAt,
                                 Supplier<RequestLog> logSupplier) {
        Runnable alertHook = cost != null && cost.signum() > 0 && apiKey != null
                ? () -> checkPostSettleAlerts(apiKey, cost, startedAt)
                : null;
        settlementQueue.submit(new BillingSettlementQueue.SettlementTask(
                userId, cost, apiKey, startedAt, logSupplier, alertHook));
    }

    /** 结算后异步评估用户低余额预警与 Key 周期预算 80%/100% 预警（未配置对应告警通道时零额外数据库查询）。 */
    public void checkPostSettleAlerts(ApiKey apiKey, BigDecimal cost, Instant now) {
        if (cost == null || cost.signum() <= 0 || apiKey == null) return;
        if (alerts.hasSubscribers(AlertEventType.USER_LOW_BALANCE)) {
            users.findById(apiKey.userId()).ifPresent(u -> {
                Account acc = u.toAccount();
                alerts.checkUserLowBalance(acc.userId(), u.toSummary().name(), acc.balance());
            });
        }
        if (apiKey.hasBudget()
                && (alerts.hasSubscribers(AlertEventType.KEY_BUDGET_EXCEEDED)
                || alerts.hasSubscribers(AlertEventType.KEY_BUDGET_WARNING))) {
            BigDecimal spent = spentInPeriod(apiKey, now);
            BigDecimal warnLine = apiKey.budgetUsd().multiply(BUDGET_WARN_RATIO);
            if (spent.compareTo(apiKey.budgetUsd()) >= 0) {
                publishKeyBudgetAlert(AlertEventType.KEY_BUDGET_EXCEEDED, apiKey, spent,
                        "当前周期花费已达预算上限，后续请求将触发降级或 402 拦截");
            } else if (spent.compareTo(warnLine) >= 0) {
                publishKeyBudgetAlert(AlertEventType.KEY_BUDGET_WARNING, apiKey, spent,
                        "当前周期花费已达到预算上限的 80% 以上，请注意控制用量");
            }
        }
    }

    private void publishKeyBudgetAlert(AlertEventType type, ApiKey key, BigDecimal spent, String summary) {
        BigDecimal pct = key.budgetUsd().signum() > 0
                ? spent.multiply(BigDecimal.valueOf(100)).divide(key.budgetUsd(), 1, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("API Key ID", "#" + key.id());
        fields.put("预算周期", key.effectiveBudgetPeriod().code());
        fields.put("当前花费", "$" + spent.stripTrailingZeros().toPlainString());
        fields.put("预算上限", "$" + key.budgetUsd().stripTrailingZeros().toPlainString() + " (" + pct + "%)");
        if (key.budgetFallbackModel() != null) {
            fields.put("超限降级模型", key.budgetFallbackModel());
        }
        alerts.publish(new AlertEvent(
                type,
                "key:" + key.id(),
                (type == AlertEventType.KEY_BUDGET_EXCEEDED ? "API Key 周期预算已用尽" : "API Key 周期预算预警") + " (#" + key.id() + ")",
                summary,
                fields,
                Instant.now()));
    }
}
