package com.lynn.gateway;

import com.lynn.gateway.Store.Channel;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.List;

/**
 * Orders channels for one request: higher priority first, then weighted rendezvous hashing on the affinity key.
 * The same key always picks the same channel (so upstream prompt caches hit), weights spread different keys,
 * and disabling one channel only moves the conversations that were on it.
 */
public final class ChannelRouter {
    private ChannelRouter() {}

    public static List<Channel> order(List<Channel> channels, String affinityKey) {
        long seed = seed(affinityKey);
        return channels.stream()
                .sorted(Comparator.comparingInt(Channel::priority).reversed()
                        .thenComparing(Comparator.comparingDouble((Channel c) -> score(seed, c)).reversed()))
                .toList();
    }

    static double score(long seed, Channel c) {
        long h = mix(seed ^ (c.id() * 0x9E3779B97F4A7C15L));
        double u = ((h >>> 11) + 0.5) / 0x1p53; // uniform in (0, 1)
        return -c.weight() / Math.log(u);
    }

    private static long seed(String key) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(d).getLong();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** SplitMix64 finalizer. */
    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
