package com.lynn.gateway.alert;

import java.math.BigDecimal;

/** 网关核心链路发往告警系统的解耦接口（测试环境默认使用 {@link #NOOP}）。 */
public interface AlertPublisher {
    AlertPublisher NOOP = new AlertPublisher() {
        @Override
        public void publish(AlertEvent event) {}

        @Override
        public void checkUserLowBalance(long userId, String userName, BigDecimal currentBalance) {}

        @Override
        public boolean hasSubscribers(AlertEventType type) {
            return false;
        }
    };

    void publish(AlertEvent event);

    /** 结算扣费后按各 Webhook 配置的低余额阈值检查是否触发余额预警。 */
    void checkUserLowBalance(long userId, String userName, BigDecimal currentBalance);

    /**
     * 快速判断是否存在订阅该事件类型的已启用告警通道（内存缓存 O(1) 判断）。
     * 业务热路径（如每次计费结算后）调用此方法可避免在未配置告警时执行额外数据库查询。
     */
    default boolean hasSubscribers(AlertEventType type) {
        return true;
    }
}
