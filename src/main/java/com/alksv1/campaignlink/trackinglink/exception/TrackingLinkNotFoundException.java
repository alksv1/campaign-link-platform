package com.alksv1.campaignlink.trackinglink.exception;

public class TrackingLinkNotFoundException extends RuntimeException {

    public TrackingLinkNotFoundException(long id) {
        super("短链不存在，ID 为 " + id);
    }

    public TrackingLinkNotFoundException(String shortCode) {
        super("短链不存在，短码为 " + shortCode);
    }
}
