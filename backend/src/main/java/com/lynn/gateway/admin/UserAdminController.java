package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ApiKeyRequest;
import com.lynn.gateway.admin.dto.BalanceResponse;
import com.lynn.gateway.admin.dto.CreatedKeyResponse;
import com.lynn.gateway.admin.dto.CreatedResponse;
import com.lynn.gateway.admin.dto.TopUpRequest;
import com.lynn.gateway.admin.dto.UserRequest;
import com.lynn.gateway.domain.ApiKeyOverview;
import com.lynn.gateway.domain.ApiKeySummary;
import com.lynn.gateway.domain.UserSummary;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin")
public class UserAdminController {
    private final UserAdminService service;

    public UserAdminController(UserAdminService service) {
        this.service = service;
    }

    @GetMapping("/users")
    public List<UserSummary> list() {
        return service.list();
    }

    @PostMapping("/users")
    public CreatedResponse create(@Valid @RequestBody UserRequest req) {
        return new CreatedResponse(service.create(req));
    }

    @PutMapping("/users/{id}")
    public void update(@PathVariable long id, @Valid @RequestBody UserRequest req) {
        service.update(id, req);
    }

    @PostMapping("/users/{id}/topup")
    public BalanceResponse topUp(@PathVariable long id, @Valid @RequestBody TopUpRequest req) {
        return new BalanceResponse(service.topUp(id, req.amount()));
    }

    @GetMapping("/users/{id}/keys")
    public List<ApiKeySummary> keys(@PathVariable long id) {
        return service.keys(id);
    }

    @PostMapping("/users/{id}/keys")
    public CreatedKeyResponse createKey(@PathVariable long id, @Valid @RequestBody ApiKeyRequest req) {
        return service.createKey(id, req);
    }

    @PutMapping("/keys/{id}")
    public void updateKey(@PathVariable long id, @Valid @RequestBody ApiKeyRequest req) {
        service.updateKey(id, req);
    }

    @GetMapping("/keys")
    public List<ApiKeyOverview> allKeys(@RequestParam(required = false) Long userId,
                                        @RequestParam(required = false) String q) {
        return service.keyOverview(userId, q);
    }

    /** Key 只停用不删除，这样历史 trace 仍能对应上。 */
    @DeleteMapping("/keys/{id}")
    public void disableKey(@PathVariable long id) {
        service.disableKey(id);
    }
}
