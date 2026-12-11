package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.Lookups;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.repository.ApiKeyRepository;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.ModelRepository;
import com.lynn.gateway.repository.UserRepository;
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
    private final ModelRepository models;

    public LookupController(UserRepository users, ChannelRepository channels, ApiKeyRepository keys,
                            ModelRepository models) {
        this.users = users;
        this.channels = channels;
        this.keys = keys;
        this.models = models;
    }

    /** 模型列表就是模型目录里的统一名。 */
    @GetMapping("/lookups")
    @Transactional(readOnly = true)
    public Lookups lookups() {
        var channelList = channels.findAllByOrderByPriorityDescIdAsc().stream().map(ChannelEntity::toSummary).toList();
        return new Lookups(
                users.findAll(Sort.by("id")).stream().map(u -> u.toSummary())
                        .map(u -> new Lookups.Item(u.id(), u.name())).toList(),
                channelList.stream().map(c -> new Lookups.Item(c.id(), c.name())).toList(),
                keys.findAll(Sort.by("id")).stream().map(k -> {
                    var s = k.toSummary();
                    return new Lookups.KeyItem(s.id(), s.name(), s.keyPrefix(), k.getUserId());
                }).toList(),
                models.findAllByOrderByNameAsc().stream().map(m -> m.getName()).toList());
    }
}
