package com.alksv1.campaignlink.campaign.web;

import com.alksv1.campaignlink.common.api.ErrorCode;

public class ApiException extends RuntimeException {
    private final ErrorCode code;

    public ApiException(ErrorCode code) {
        super(code.defaultMessage());
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}
