package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ApplyOfficialPricingRequest;
import com.lynn.gateway.admin.dto.ApplyOfficialPricingResult;
import com.lynn.gateway.admin.dto.ModelFallbackPolicyRequest;
import com.lynn.gateway.admin.dto.ModelRequest;
import com.lynn.gateway.admin.dto.OfficialPricingCatalogView;
import com.lynn.gateway.domain.CatalogModel;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 模型名里可能有「/」，所以放在请求体或查询参数里，不放路径里。 */
@RestController
@RequestMapping("/admin/models")
public class ModelAdminController {
    private final ModelAdminService service;

    public ModelAdminController(ModelAdminService service) {
        this.service = service;
    }

    @GetMapping
    public List<CatalogModel> list() {
        return service.list();
    }

    @PutMapping
    public void put(@Valid @RequestBody ModelRequest req) {
        service.put(req);
    }

    @PutMapping("/fallback-policy")
    public void putFallbackPolicy(@Valid @RequestBody ModelFallbackPolicyRequest req) {
        service.putFallbackPolicy(req);
    }

    @DeleteMapping
    public void delete(@RequestParam String name) {
        service.delete(name);
    }

    @GetMapping("/official-pricing")
    public OfficialPricingCatalogView officialPricing(@RequestParam(defaultValue = "false") boolean refresh) {
        return service.officialPricing(refresh);
    }

    @PostMapping("/apply-official-pricing")
    public ApplyOfficialPricingResult applyOfficialPricing(@RequestBody ApplyOfficialPricingRequest req) {
        return service.applyOfficialPricing(req);
    }
}
