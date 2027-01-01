package com.alksv1.campaignlink.shortlink.click;

public enum ClickEventsDegradationLevel {

    NORMAL(0, "normal"),
    SHEDDING(1, "shedding");

    private final int code;
    private final String tagValue;

    ClickEventsDegradationLevel(int code, String tagValue) {
        this.code = code;
        this.tagValue = tagValue;
    }

    public int code() {
        return code;
    }

    public String tagValue() {
        return tagValue;
    }
}
