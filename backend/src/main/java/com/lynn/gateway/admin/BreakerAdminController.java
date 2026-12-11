package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.BreakerRuleRequest;
import com.lynn.gateway.admin.dto.BreakerRuleView;
import com.lynn.gateway.admin.dto.BreakerSettingsBody;
import com.lynn.gateway.admin.dto.BreakerSettingsView;
import com.lynn.gateway.admin.dto.CreatedResponse;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 全局熔断配置和自定义熔断规则，保存后立即生效。 */
@RestController
@RequestMapping("/admin/breaker")
public class BreakerAdminController {
    private final BreakerAdminService service;

    public BreakerAdminController(BreakerAdminService service) {
        this.service = service;
    }

    @GetMapping("/settings")
    public BreakerSettingsView settings() {
        return service.settings();
    }

    @PutMapping("/settings")
    public BreakerSettingsView saveSettings(@Valid @RequestBody BreakerSettingsBody body) {
        return service.saveSettings(body);
    }

    @DeleteMapping("/settings")
    public BreakerSettingsView resetSettings() {
        return service.resetSettings();
    }

    @GetMapping("/rules")
    public List<BreakerRuleView> rules() {
        return service.rules();
    }

    @PostMapping("/rules")
    public CreatedResponse createRule(@Valid @RequestBody BreakerRuleRequest req) {
        return new CreatedResponse(service.createRule(req));
    }

    @PutMapping("/rules/{id}")
    public void updateRule(@PathVariable long id, @Valid @RequestBody BreakerRuleRequest req) {
        service.updateRule(id, req);
    }

    @DeleteMapping("/rules/{id}")
    public void deleteRule(@PathVariable long id) {
        service.deleteRule(id);
    }
}
