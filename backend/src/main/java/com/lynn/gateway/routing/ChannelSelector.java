package com.lynn.gateway.routing;

import com.lynn.gateway.domain.Channel;
import java.util.List;

/** 决定一个请求依次尝试哪些渠道。 */
public interface ChannelSelector {

    /**
     * @param candidates  支持所请求模型的已启用渠道
     * @param affinityKey 标识调用方的会话；相同的 key 应得到相同的顺序
     * @return 按尝试顺序排好的渠道；第一个是首选，其余用于失败切换
     */
    List<Channel> order(List<Channel> candidates, String affinityKey);
}
