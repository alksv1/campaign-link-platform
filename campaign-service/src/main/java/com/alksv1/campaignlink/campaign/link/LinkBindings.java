package com.alksv1.campaignlink.campaign.link;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;

@Component
public class LinkBindings {
    public record Binding(long campaignId, String channel) {}

    private final Cache<String, Binding> cache = Caffeine.newBuilder().maximumSize(50_000).build();
    private final LinkMapper links;

    public LinkBindings(LinkMapper links) {
        this.links = links;
    }

    public Binding resolve(String code) {
        return cache.get(code, key -> {
            CampaignLink link = links.byCode(key);
            return link == null ? null : new Binding(link.campaignId(), link.channel());
        });
    }

    public void remember(CampaignLink link) {
        cache.put(link.shortCode(), new Binding(link.campaignId(), link.channel()));
    }
}
