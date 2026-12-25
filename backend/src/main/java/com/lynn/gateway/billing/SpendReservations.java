package com.lynn.gateway.billing;

import java.math.BigDecimal;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 在途请求的预计花费占用，防止余额或预算快用完时被并发请求一起冲过头。
 * shortcut: 只在本实例内生效，N 个实例最多放大 N 倍；要精确到全局时改放 Redis。
 */
@Component
public class SpendReservations {
    private final ConcurrentHashMap<String, BigDecimal> held = new ConcurrentHashMap<>();

    /** 已占用金额还没到可用额度就放行并占用；判断与占用是同一个原子操作。 */
    public boolean tryHold(String owner, BigDecimal amount, BigDecimal available) {
        boolean[] ok = {false};
        held.compute(owner, (_, current) -> {
            BigDecimal used = current == null ? BigDecimal.ZERO : current;
            ok[0] = used.compareTo(available) < 0;
            return ok[0] ? used.add(amount) : current;
        });
        return ok[0];
    }

    public void release(String owner, BigDecimal amount) {
        held.computeIfPresent(owner, (_, current) -> {
            BigDecimal left = current.subtract(amount);
            return left.signum() <= 0 ? null : left;
        });
    }
}
