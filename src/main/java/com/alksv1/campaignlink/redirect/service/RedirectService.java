package com.alksv1.campaignlink.redirect.service;

import com.alksv1.campaignlink.redirect.dto.RedirectTarget;

public interface RedirectService {

    RedirectTarget resolve(String shortCode);
}
