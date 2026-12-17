package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.AdminTokenRequest;
import com.lynn.gateway.admin.dto.AdminTokenView;
import com.lynn.gateway.admin.dto.AdminWhoAmIView;
import com.lynn.gateway.admin.dto.CreatedAdminTokenResponse;
import com.lynn.gateway.security.AdminAuthInterceptor;
import com.lynn.gateway.security.AdminPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 面向外部 Agent / CLI 的管理访问令牌签发、吊销与身份自检接口。 */
@RestController
@RequestMapping("/admin")
public class AdminTokenController {
    private final AdminTokenService service;

    public AdminTokenController(AdminTokenService service) {
        this.service = service;
    }

    /** 校验当前管理令牌并返回主体名称、权限范围与过期时间（供 CLI {@code llmgw auth whoami} 调用）。 */
    @GetMapping("/auth/whoami")
    public AdminWhoAmIView whoAmI(HttpServletRequest req) {
        AdminPrincipal p = (AdminPrincipal) req.getAttribute(AdminAuthInterceptor.PRINCIPAL_ATTR);
        if (p == null) p = AdminPrincipal.MASTER;
        return new AdminWhoAmIView(
                p.master(),
                p.tokenId(),
                p.name(),
                p.scopes().stream().sorted().toList(),
                p.expiresAt());
    }

    @GetMapping("/tokens")
    public List<AdminTokenView> list() {
        return service.list();
    }

    @PostMapping("/tokens")
    @ResponseStatus(HttpStatus.CREATED)
    public CreatedAdminTokenResponse create(@Valid @RequestBody AdminTokenRequest req) {
        return service.create(req);
    }

    @PutMapping("/tokens/{id}")
    public AdminTokenView update(@PathVariable long id, @Valid @RequestBody AdminTokenRequest req) {
        return service.update(id, req);
    }

    @DeleteMapping("/tokens/{id}")
    public void delete(@PathVariable long id) {
        service.delete(id);
    }
}
