package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.AlertTestResult;
import com.lynn.gateway.admin.dto.AlertWebhookRequest;
import com.lynn.gateway.admin.dto.AlertWebhookView;
import com.lynn.gateway.alert.AlertDispatcher;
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

/** 告警通知 Webhook 管理与测试接口。 */
@RestController
@RequestMapping("/admin/alerts/webhooks")
public class AlertAdminController {
    private final AlertDispatcher dispatcher;

    public AlertAdminController(AlertDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @GetMapping
    public List<AlertWebhookView> list() {
        return dispatcher.list();
    }

    @PostMapping
    public AlertWebhookView create(@Valid @RequestBody AlertWebhookRequest req) {
        return dispatcher.create(req);
    }

    @PutMapping("/{id}")
    public AlertWebhookView update(@PathVariable long id, @Valid @RequestBody AlertWebhookRequest req) {
        return dispatcher.update(id, req);
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable long id) {
        dispatcher.delete(id);
    }

    @PostMapping("/{id}/test")
    public AlertTestResult test(@PathVariable long id) {
        return dispatcher.sendTest(id);
    }
}
