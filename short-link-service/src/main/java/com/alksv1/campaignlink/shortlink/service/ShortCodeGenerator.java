package com.alksv1.campaignlink.shortlink.service;

public interface ShortCodeGenerator {

    String generate(String seed, String targetUrl);

    String generate(String seed, String targetUrl, String salt);
}
