package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ChannelRequest;
import com.lynn.gateway.admin.dto.CreatedResponse;
import com.lynn.gateway.breaker.ChannelHealthStatus;
import com.lynn.gateway.domain.ChannelSummary;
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

@RestController
@RequestMapping("/admin/channels")
public class ChannelAdminController {
    private final ChannelAdminService service;

    public ChannelAdminController(ChannelAdminService service) {
        this.service = service;
    }

    @GetMapping
    public List<ChannelSummary> list() {
        return service.list();
    }

    @PostMapping
    public CreatedResponse create(@Valid @RequestBody ChannelRequest req) {
        return new CreatedResponse(service.create(req));
    }

    @PutMapping("/{id}")
    public void update(@PathVariable long id, @Valid @RequestBody ChannelRequest req) {
        service.update(id, req);
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable long id) {
        service.delete(id);
    }

    /** 所有渠道当前的熔断状态。 */
    @GetMapping("/health")
    public List<ChannelHealthStatus> health() {
        return service.health();
    }

    @PostMapping("/{id}/reset-breaker")
    public void resetBreaker(@PathVariable long id) {
        service.resetBreaker(id);
    }
}
