package com.lynn.gateway.admin.dto;

import com.lynn.gateway.breaker.BreakerSettings;
import java.util.List;

public record BreakerRuleView(long id, String name, List<Integer> statusCodes, String keyword, int openSeconds,
                              boolean enabled) {

    public static BreakerRuleView of(BreakerSettings.CustomRule r) {
        return new BreakerRuleView(r.id(), r.name(), r.statusCodes().stream().sorted().toList(), r.keyword(),
                (int) r.openDuration().toSeconds(), r.enabled());
    }
}
