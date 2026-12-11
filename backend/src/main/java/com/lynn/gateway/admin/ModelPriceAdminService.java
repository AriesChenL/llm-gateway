package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ModelPriceRequest;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.entity.ModelPriceEntity;
import com.lynn.gateway.repository.ModelPriceRepository;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ModelPriceAdminService {
    private final ModelPriceRepository prices;

    public ModelPriceAdminService(ModelPriceRepository prices) {
        this.prices = prices;
    }

    @Transactional(readOnly = true)
    public List<ModelPrice> list() {
        return prices.findAllByOrderByNameAsc().stream().map(ModelPriceEntity::toPrice).toList();
    }

    /** 新建或覆盖一个模型的价格。 */
    @Transactional
    public void put(ModelPriceRequest req) {
        prices.save(ModelPriceEntity.of(new ModelPrice(req.name().trim(), req.inputPrice(), req.outputPrice(),
                req.cacheReadPrice(), req.cacheWritePrice())));
    }

    @Transactional
    public void delete(String name) {
        prices.deleteById(name);
    }
}
