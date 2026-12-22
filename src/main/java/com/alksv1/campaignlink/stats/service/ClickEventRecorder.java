package com.alksv1.campaignlink.stats.service;

import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;

public interface ClickEventRecorder {

    void record(ClickEventRecordCommand command);
}
