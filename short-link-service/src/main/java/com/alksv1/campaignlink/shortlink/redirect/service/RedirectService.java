package com.alksv1.campaignlink.shortlink.redirect.service;

import com.alksv1.campaignlink.shortlink.redirect.dto.RedirectTarget;

public interface RedirectService {

    RedirectTarget resolve(String shortCode);
}
