package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.Lookups;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.entity.ModelPriceEntity;
import com.lynn.gateway.repository.ApiKeyRepository;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.ModelPriceRepository;
import com.lynn.gateway.repository.UserRepository;
import java.util.TreeSet;
import org.springframework.data.domain.Sort;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin")
public class LookupController {
    private final UserRepository users;
    private final ChannelRepository channels;
    private final ApiKeyRepository keys;
    private final ModelPriceRepository prices;

    public LookupController(UserRepository users, ChannelRepository channels, ApiKeyRepository keys,
                            ModelPriceRepository prices) {
        this.users = users;
        this.channels = channels;
        this.keys = keys;
        this.prices = prices;
    }

    /** 模型列表取「有价格的」和「渠道里配置的」的并集。 */
    @GetMapping("/lookups")
    @Transactional(readOnly = true)
    public Lookups lookups() {
        TreeSet<String> models = new TreeSet<>();
        prices.findAll().stream().map(ModelPriceEntity::toPrice).forEach(p -> models.add(p.name()));
        var channelList = channels.findAllByOrderByPriorityDescIdAsc().stream().map(ChannelEntity::toSummary).toList();
        channelList.forEach(c -> models.addAll(c.models()));
        return new Lookups(
                users.findAll(Sort.by("id")).stream().map(u -> u.toSummary())
                        .map(u -> new Lookups.Item(u.id(), u.name())).toList(),
                channelList.stream().map(c -> new Lookups.Item(c.id(), c.name())).toList(),
                keys.findAll(Sort.by("id")).stream().map(k -> {
                    var s = k.toSummary();
                    return new Lookups.KeyItem(s.id(), s.name(), s.keyPrefix(), k.getUserId());
                }).toList(),
                models.stream().toList());
    }
}
