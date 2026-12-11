package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ChannelRequest;
import com.lynn.gateway.admin.dto.ChannelTestRequest;
import com.lynn.gateway.admin.dto.ChannelTestResult;
import com.lynn.gateway.admin.dto.CreatedResponse;
import com.lynn.gateway.admin.dto.UpstreamModels;
import com.lynn.gateway.admin.dto.UpstreamModelsRequest;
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
    private final ChannelTester tester;

    public ChannelAdminController(ChannelAdminService service, ChannelTester tester) {
        this.service = service;
        this.tester = tester;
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

    /** 用渠道配置发一个最小请求，验证 Key 和网络；不计费、不写 trace、不影响熔断。 */
    @PostMapping("/{id}/test")
    public ChannelTestResult test(@PathVariable long id, @RequestBody(required = false) ChannelTestRequest req) {
        return tester.test(id, req == null ? null : req.model());
    }

    /** 拉取上游可用的模型名，给渠道配置里的「上游模型名」下拉框用。 */
    @PostMapping("/upstream-models")
    public UpstreamModels upstreamModels(@RequestBody UpstreamModelsRequest req) {
        return tester.upstreamModels(req);
    }
}
