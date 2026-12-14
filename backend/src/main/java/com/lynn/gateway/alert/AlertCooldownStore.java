package com.lynn.gateway.alert;

/**
 * 告警防刷屏冷却存储抽象：
 * <ul>
 *   <li>单机模式使用 {@link LocalAlertCooldownStore}（带过期自动清理与容量上限保护）；</li>
 *   <li>Redis 多实例模式使用 {@link RedisAlertCooldownStore}（原子 {@code SET NX EX} 跨副本去重，避免多副本重复刷屏）。</li>
 * </ul>
 */
public interface AlertCooldownStore {

    /**
     * 尝试申请发送权限：若该冷却键不在冷却期内则记录冷却并返回 {@code true}；仍在冷却期内则返回 {@code false}。
     */
    boolean tryAcquire(String cooldownKey, int cooldownSeconds);
}
