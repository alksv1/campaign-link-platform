package com.alksv1.campaignlink.stats.model;

import java.util.List;

/**
 * 携带全局唯一 {@code batchId} 的分钟级点击聚合批次。
 */
public record ClickStatsBatch(
        String batchId,
        List<ClickStatsBucket> buckets
) {

    public static final int MAX_BATCH_ID_LENGTH = 64;

    public ClickStatsBatch {
        if (batchId == null || batchId.isBlank()) {
            throw new IllegalArgumentException("batchId must not be blank");
        }
        batchId = batchId.trim();
        if (batchId.length() > MAX_BATCH_ID_LENGTH) {
            throw new IllegalArgumentException("batchId length must not exceed " + MAX_BATCH_ID_LENGTH);
        }
        if (buckets == null) {
            throw new IllegalArgumentException("buckets must not be null");
        }
        for (ClickStatsBucket bucket : buckets) {
            if (bucket == null) {
                throw new IllegalArgumentException("buckets must not contain null elements");
            }
        }
        buckets = List.copyOf(buckets);
    }
}
