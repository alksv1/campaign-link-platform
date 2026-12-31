package com.alksv1.campaignlink.hotkey;

import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;
import com.alksv1.campaignlink.hotkey.support.HeavyKeeperSketch;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HeavyKeeperSketchTest {

    @Test
    void identifiesZipfElephantsWithHighRecallUnderHeavySingleHitScanPollution() {
        int keySpace = 1_000;
        int zipfSamples = 120_000;
        int scanPollutionKeys = 50_000;
        int topK = 50;
        double skew = 1.25;

        double[] cdf = new double[keySpace];
        double harmonic = 0.0;
        for (int rank = 1; rank <= keySpace; rank++) {
            harmonic += 1.0 / Math.pow(rank, skew);
            cdf[rank - 1] = harmonic;
        }
        for (int i = 0; i < keySpace; i++) {
            cdf[i] /= harmonic;
        }

        HeavyKeeperSketch sketch = new HeavyKeeperSketch(4, 1024, topK, 1.08, 0x1234_5678_9ABC_DEF0L);
        Map<String, Long> exactCounts = new HashMap<>();
        Random random = new Random(20260615L);

        // 交错注入 Zipf 倾斜流量与 50,000 个单次随机扫描污染 Key
        int scanInjected = 0;
        for (int i = 0; i < zipfSamples; i++) {
            int rankIdx = sampleZipfIndex(cdf, random.nextDouble());
            String key = "zipf-" + rankIdx;
            sketch.add(key);
            exactCounts.merge(key, 1L, Long::sum);

            if (scanInjected < scanPollutionKeys && (i % 2 == 0)) {
                sketch.add("scan-" + scanInjected);
                scanInjected++;
            }
        }
        while (scanInjected < scanPollutionKeys) {
            sketch.add("scan-" + scanInjected);
            scanInjected++;
        }

        List<String> trueTop10 = exactCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(10)
                .map(Map.Entry::getKey)
                .toList();

        List<HotkeyEntry> snapshot = sketch.snapshotTopK();
        assertThat(sketch.trackedCount()).isLessThanOrEqualTo(topK);
        assertThat(snapshot).hasSizeLessThanOrEqualTo(topK);

        Set<String> detectedTopKeys = snapshot.stream()
                .map(HotkeyEntry::key)
                .collect(Collectors.toSet());
        long top10Hits = trueTop10.stream().filter(detectedTopKeys::contains).count();
        assertThat(top10Hits).isGreaterThanOrEqualTo(9L);

        // 真实 Top-1 象流必须排在榜首且估算值接近真实频次，单次扫描污染 Key 不得混入 Top-10
        String trueTop1 = trueTop10.get(0);
        long trueTop1Count = exactCounts.get(trueTop1);
        assertThat(snapshot.get(0).key()).isEqualTo(trueTop1);
        assertThat(snapshot.get(0).estimatedCount()).isGreaterThan((long) (trueTop1Count * 0.85));
        assertThat(snapshot.subList(0, 10)).noneMatch(entry -> entry.key().startsWith("scan-"));
    }

    @Test
    void protectsHeavyKeyFromCollisionsWhileRapidlyEvictingColdKey() {
        // 1x1 桶保证所有不同 Key 100% 发生哈希碰撞，精确验证指数碰撞衰减
        HeavyKeeperSketch heavySketch = new HeavyKeeperSketch(1, 1, 5, 1.08, 987654321L);
        for (int i = 0; i < 1_000; i++) {
            heavySketch.add("elephant");
        }
        // 500 个不同冷 Key 持续碰撞，count=1000 时 b^-1000 < 1e-12 衰减概率为 0，象流完好无损
        for (int i = 0; i < 500; i++) {
            heavySketch.add("mouse-" + i);
        }

        List<HotkeyEntry> heavySnapshot = heavySketch.snapshotTopK();
        assertThat(heavySnapshot).containsExactly(new HotkeyEntry("elephant", 1_000L));

        // 同样在 1x1 桶中：冷 Key 计数=1，在数次碰撞内必然被快速衰减并驱逐
        HeavyKeeperSketch coldSketch = new HeavyKeeperSketch(1, 1, 1, 1.08, 123456789L);
        coldSketch.add("cold-victim");
        for (int i = 0; i < 20; i++) {
            coldSketch.add("challenger", 2L);
        }
        List<HotkeyEntry> coldSnapshot = coldSketch.snapshotTopK();
        assertThat(coldSnapshot).hasSize(1);
        assertThat(coldSnapshot.get(0).key()).isEqualTo("challenger");
        assertThat(coldSnapshot.get(0).estimatedCount()).isGreaterThan(10L);

        // 覆盖 DECAY_TABLE_SIZE(256) 与 decayCutoffCount(~359) 中间区间的动态指数概率分支
        HeavyKeeperSketch midSketch = new HeavyKeeperSketch(1, 1, 2, 1.08, 424242L);
        midSketch.add("mid-heavy", 260L);
        midSketch.add("mid-collider", 5L);
        assertThat(midSketch.snapshotTopK().get(0).key()).isEqualTo("mid-heavy");
    }

    @Test
    void decaysStaleElephantsByHalfPerCyclePrunesZeroesAndAllowsNewElephantsToOvertake() {
        HeavyKeeperSketch sketch = new HeavyKeeperSketch(4, 256, 10, 1.08, 777L);

        sketch.add("old-elephant", 200L);
        sketch.add("one-hit-wonder", 1L);
        assertThat(sketch.trackedCount()).isEqualTo(2);

        // 第 1 次半衰期衰减：200 -> 100，1 -> 0（自动裁剪）
        sketch.decayAll();
        assertThat(sketch.trackedCount()).isEqualTo(1);
        assertThat(sketch.snapshotTopK()).containsExactly(new HotkeyEntry("old-elephant", 100L));

        // 第 2 次半衰期衰减：100 -> 50
        sketch.decayAll();
        assertThat(sketch.snapshotTopK()).containsExactly(new HotkeyEntry("old-elephant", 50L));

        // 新热点爆发（120 次），干净反超陈旧热点占据榜首
        sketch.add("new-elephant", 120L);
        assertThat(sketch.snapshotTopK()).containsExactly(
                new HotkeyEntry("new-elephant", 120L),
                new HotkeyEntry("old-elephant", 50L)
        );

        // 持续半衰期衰减直至全部归零并清空堆与草图
        for (int i = 0; i < 10; i++) {
            sketch.decayAll();
        }
        assertThat(sketch.trackedCount()).isZero();
        assertThat(sketch.snapshotTopK()).isEmpty();
    }

    @Test
    void enforcesMinHeapBoundsDescendingOrderAndAscendingKeyTieBreaking() {
        HeavyKeeperSketch sketch = new HeavyKeeperSketch(4, 512, 4, 1.08, 0L);

        assertThat(sketch.depth()).isEqualTo(4);
        assertThat(sketch.width()).isEqualTo(512);
        assertThat(sketch.topKCapacity()).isEqualTo(4);
        assertThat(sketch.trackedCount()).isZero();
        assertThat(sketch.snapshotTopK()).isEmpty();

        // 写入超过 topK=4 的多个 Key（包含同频次 Key 验证字典序平局裁决）
        sketch.add("key-c", 30L);
        sketch.add("key-a", 30L);
        sketch.add("key-b", 30L);
        sketch.add("key-low", 5L);
        sketch.add("key-top", 100L);
        sketch.add("key-mid", 50L);

        // 已在堆内的 Key 继续累加，验证堆内更新 + siftDown 保持不变式
        sketch.add("key-b", 20L);

        List<HotkeyEntry> snapshot = sketch.snapshotTopK();
        assertThat(sketch.trackedCount()).isEqualTo(4);
        assertThat(snapshot).containsExactly(
                new HotkeyEntry("key-top", 100L),
                new HotkeyEntry("key-b", 50L),
                new HotkeyEntry("key-mid", 50L),
                new HotkeyEntry("key-a", 30L)
        );

        // 返回快照必须不可变
        assertThatThrownBy(() -> snapshot.add(new HotkeyEntry("x", 1L)))
                .isInstanceOf(UnsupportedOperationException.class);

        // 饱和加法防溢出验证
        HeavyKeeperSketch satSketch = new HeavyKeeperSketch(2, 64, 2, 1.08);
        satSketch.add("huge", Long.MAX_VALUE - 5L);
        satSketch.add("huge", 100L);
        assertThat(satSketch.snapshotTopK()).containsExactly(new HotkeyEntry("huge", Long.MAX_VALUE));
    }

    @Test
    void validatesConstructorAndAddArguments() {
        assertThatThrownBy(() -> new HeavyKeeperSketch(0, 64, 10, 1.08))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HeavyKeeperSketch(4, 0, 10, 1.08))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HeavyKeeperSketch(65536, 65536, 10, 1.08))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HeavyKeeperSketch(4, 64, 0, 1.08))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HeavyKeeperSketch(4, 64, 10, Double.NaN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HeavyKeeperSketch(4, 64, 10, 1.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HeavyKeeperSketch(4, 64, 10, 2.01))
                .isInstanceOf(IllegalArgumentException.class);

        HeavyKeeperSketch sketch = new HeavyKeeperSketch(2, 64, 5, 1.08);
        assertThatThrownBy(() -> sketch.add(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> sketch.add("   "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> sketch.add("valid", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> sketch.add("valid", -1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static int sampleZipfIndex(double[] cdf, double u) {
        int lo = 0;
        int hi = cdf.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cdf[mid] < u) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }
}
