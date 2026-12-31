package com.alksv1.campaignlink.hotkey.service;

import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;

import java.time.Duration;
import java.util.List;

/**
 * 热点短码实时探测服务接口。
 *
 * <p>写路径 {@link #recordAccess(String)} 严格保持 O(1) 非阻塞，读路径 {@link #topK()} 与
 * {@link #estimateCount(String)} 直接无锁读取不可变快照。</p>
 */
public interface HotkeyDetector {

    /**
     * 以 O(1) 非阻塞方式上报一次短码访问样本。
     */
    void recordAccess(String shortCode);

    /**
     * 无锁获取当前 Top-K 不可变热点快照（按估算访问次数降序排列）。
     */
    List<HotkeyEntry> topK();

    /**
     * 无锁获取至多 {@code limit} 条热点条目。
     */
    List<HotkeyEntry> topK(int limit);

    /**
     * 无锁 O(1) 查询指定短码在当前 Top-K 快照中的估算计数，未上榜返回 {@code 0L}。
     */
    long estimateCount(String shortCode);

    /**
     * 确定性同步屏障：等待当前队列中的采样全部消费、执行到期半衰期衰减并发布最新快照。
     */
    void flushNow();

    /**
     * 带超时上限的确定性同步屏障。
     */
    void flushNow(Duration timeout);
}
