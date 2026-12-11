package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ModelPriceRequest;
import com.lynn.gateway.domain.ModelPrice;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 模型名里可能有「/」，所以放在请求体或查询参数里，不放路径里。 */
@RestController
@RequestMapping("/admin/models")
public class ModelPriceAdminController {
    private final ModelPriceAdminService service;

    public ModelPriceAdminController(ModelPriceAdminService service) {
        this.service = service;
    }

    @GetMapping
    public List<ModelPrice> list() {
        return service.list();
    }

    @PutMapping
    public void put(@Valid @RequestBody ModelPriceRequest req) {
        service.put(req);
    }

    @DeleteMapping
    public void delete(@RequestParam String name) {
        service.delete(name);
    }
}
