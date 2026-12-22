package com.alksv1.campaignlink.trackinglink.service;

public interface ShortCodeGenerator {

    String generate(long campaignId, String targetUrl);

    String generate(long campaignId, String targetUrl, String salt);
}
