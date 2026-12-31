package com.alksv1.campaignlink.hotkey.support;

import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

/**
 * 零依赖、论文忠实实现的 HeavyKeeper 固定内存 Top-K 象流探测草图（单写线程封闭，零内部锁）。
 *
 * <p>核心数据结构与算法：
 * <ol>
 *   <li>使用扁平原始数组 {@code fingerprints[depth * width]} 与 {@code counts[depth * width]}，
 *       严格保证内存占用为 {@code O(d * w + K)}，与历史上出现过的去重 Key 总数无关；</li>
 *   <li>每行采用独立 64-bit 种子与 SplitMix64 混洗计算桶索引及非零 64-bit 指纹（{@code 0L} 严格表示空桶）；</li>
 *   <li>碰撞时采用预计算指数衰减表 {@code b^{-C}} 驱动概率衰减（Count-with-Exponential-Decay）：
 *       大象流高计数下衰减概率指数级趋近于 0，能够抵御海量单次冷 Key 扫描污染，
 *       而小象/冷 Key 在碰撞下会被迅速衰减并驱逐；</li>
 *   <li>配合手写有界二叉最小堆（容量 {@code <= topK}）及伴随索引表 {@code keyToHeapIndex}，
 *       以及周期性半衰期减半 {@link #decayAll()}，避免过时热点长期霸占 Top-K。</li>
 * </ol></p>
 */
public final class HeavyKeeperSketch {

    public static final long DEFAULT_PRNG_SEED = 0x9E3779B97F4A7C15L;

    private static final int DECAY_TABLE_SIZE = 256;
    private static final double DECAY_PROB_EPSILON = 1e-12;
    private static final long MAX_DECAY_ATTEMPTS_PER_ADD = 1024L;
    private static final long ROW_SEED_BASE = 0x517CC1B727220A95L;
    private static final long ROW_SEED_INCREMENT = 0x9E3779B97F4A7C15L;

    private static final Comparator<HotkeyEntry> SNAPSHOT_COMPARATOR =
            Comparator.comparingLong(HotkeyEntry::estimatedCount).reversed()
                    .thenComparing(HotkeyEntry::key);

    private final int depth;
    private final int width;
    private final int topK;
    private final double decayBase;
    private final long[] rowSeeds;
    private final long[] fingerprints;
    private final long[] counts;
    private final double[] decayProbTable;
    private final long decayCutoffCount;

    private final HeapNode[] heap;
    private final HashMap<String, Integer> keyToHeapIndex;
    private int heapSize;

    private long prngState;

    public HeavyKeeperSketch(int depth, int width, int topK, double decayBase) {
        this(depth, width, topK, decayBase, DEFAULT_PRNG_SEED);
    }

    public HeavyKeeperSketch(int depth, int width, int topK, double decayBase, long prngSeed) {
        if (depth < 1) {
            throw new IllegalArgumentException("depth must be at least 1");
        }
        if (width < 1) {
            throw new IllegalArgumentException("width must be at least 1");
        }
        if ((long) depth * (long) width > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("depth * width exceeds maximum array size");
        }
        if (topK < 1) {
            throw new IllegalArgumentException("topK must be at least 1");
        }
        if (!Double.isFinite(decayBase) || decayBase <= 1.0 || decayBase > 2.0) {
            throw new IllegalArgumentException("decayBase must be finite and in (1.0, 2.0]");
        }

        this.depth = depth;
        this.width = width;
        this.topK = topK;
        this.decayBase = decayBase;

        int totalSlots = depth * width;
        this.fingerprints = new long[totalSlots];
        this.counts = new long[totalSlots];

        this.rowSeeds = new long[depth];
        long seedCursor = ROW_SEED_BASE;
        for (int r = 0; r < depth; r++) {
            seedCursor += ROW_SEED_INCREMENT;
            this.rowSeeds[r] = mix64(seedCursor);
        }

        this.decayProbTable = new double[DECAY_TABLE_SIZE];
        for (int c = 0; c < DECAY_TABLE_SIZE; c++) {
            double prob = Math.pow(decayBase, -c);
            this.decayProbTable[c] = prob < DECAY_PROB_EPSILON ? 0.0 : prob;
        }
        double cutoff = Math.ceil(-Math.log(DECAY_PROB_EPSILON) / Math.log(decayBase));
        this.decayCutoffCount = cutoff >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(1L, (long) cutoff);

        this.heap = new HeapNode[topK];
        this.keyToHeapIndex = HashMap.newHashMap(topK);
        this.heapSize = 0;
        this.prngState = prngSeed == 0L ? DEFAULT_PRNG_SEED : prngSeed;
    }

    /**
     * 记录一次权重为 1 的访问。
     */
    public void add(String key) {
        add(key, 1L);
    }

    /**
     * 向 HeavyKeeper 草图与有界最小堆写入指定权重的访问记录。
     */
    public void add(String key, long weight) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        if (weight < 1L) {
            throw new IllegalArgumentException("weight must be at least 1");
        }

        int len = key.length();
        long h1 = 0x9E3779B97F4A7C15L ^ ((long) len * 0xBF58476D1CE4E5B9L);
        long h2 = 0xC2B2AE3D27D4EB4FL ^ ((long) len * 0x94D049BB133111EBL);
        for (int i = 0; i < len; i++) {
            char c = key.charAt(i);
            h1 = Long.rotateLeft(h1 ^ c, 27) * 0x9E3779B97F4A7C15L;
            h2 = Long.rotateLeft(h2 ^ (c * 0x517CC1B727220A95L), 31) * 0x94D049BB133111EBL;
        }
        h1 = mix64(h1);
        h2 = mix64(h2);

        long fpHash = mix64(h1 ^ Long.rotateLeft(h2, 17));
        long fp = fpHash == 0L ? 1L : fpHash;

        long maxCount = 0L;
        for (int r = 0; r < depth; r++) {
            long rowHash = mix64(h1 + ((r + 1L) * h2) + rowSeeds[r]);
            int bucketIdx = (int) ((rowHash >>> 1) % width);
            int slot = (r * width) + bucketIdx;

            long currentCount = counts[slot];
            if (currentCount == 0L) {
                fingerprints[slot] = fp;
                counts[slot] = weight;
                if (weight > maxCount) {
                    maxCount = weight;
                }
            } else if (fingerprints[slot] == fp) {
                long updated = saturatingAdd(currentCount, weight);
                counts[slot] = updated;
                if (updated > maxCount) {
                    maxCount = updated;
                }
            } else {
                long maxAttempts = Math.min(weight, MAX_DECAY_ATTEMPTS_PER_ADD);
                for (long attempt = 0L; attempt < maxAttempts; attempt++) {
                    double prob = decayProbability(currentCount);
                    if (prob <= 0.0) {
                        break;
                    }
                    if (nextUniform() < prob) {
                        currentCount--;
                        if (currentCount == 0L) {
                            long remainingWeight = weight - attempt;
                            fingerprints[slot] = fp;
                            counts[slot] = remainingWeight;
                            if (remainingWeight > maxCount) {
                                maxCount = remainingWeight;
                            }
                            break;
                        }
                        counts[slot] = currentCount;
                    }
                }
            }
        }

        if (maxCount > 0L) {
            updateMinHeap(key, maxCount);
        }
    }

    /**
     * 周期性半衰期减半：将草图全部桶计数与最小堆节点计数右移 1 位，清空归零桶与节点并重建最小堆不变式。
     */
    public void decayAll() {
        for (int i = 0; i < counts.length; i++) {
            long decayed = counts[i] >>> 1;
            counts[i] = decayed;
            if (decayed == 0L) {
                fingerprints[i] = 0L;
            }
        }

        int writeIdx = 0;
        for (int readIdx = 0; readIdx < heapSize; readIdx++) {
            HeapNode node = heap[readIdx];
            long decayed = node.count >>> 1;
            if (decayed > 0L) {
                node.count = decayed;
                heap[writeIdx] = node;
                writeIdx++;
            }
        }
        for (int i = writeIdx; i < heapSize; i++) {
            heap[i] = null;
        }
        heapSize = writeIdx;

        keyToHeapIndex.clear();
        for (int i = 0; i < heapSize; i++) {
            keyToHeapIndex.put(heap[i].key, i);
        }
        for (int i = (heapSize >>> 1) - 1; i >= 0; i--) {
            siftDown(i);
        }
    }

    /**
     * 返回当前 Top-K 不可变快照，按估算计数降序排列、同计数按键字典序升序排列。
     */
    public List<HotkeyEntry> snapshotTopK() {
        if (heapSize == 0) {
            return List.of();
        }
        List<HotkeyEntry> entries = new ArrayList<>(heapSize);
        for (int i = 0; i < heapSize; i++) {
            HeapNode node = heap[i];
            entries.add(new HotkeyEntry(node.key, node.count));
        }
        entries.sort(SNAPSHOT_COMPARATOR);
        return List.copyOf(entries);
    }

    public int depth() {
        return depth;
    }

    public int width() {
        return width;
    }

    public int topKCapacity() {
        return topK;
    }

    public int trackedCount() {
        return heapSize;
    }

    private void updateMinHeap(String key, long count) {
        Integer existingIndex = keyToHeapIndex.get(key);
        if (existingIndex != null) {
            int idx = existingIndex;
            HeapNode node = heap[idx];
            if (count > node.count) {
                node.count = count;
                siftDown(idx);
            }
            return;
        }

        if (heapSize < topK) {
            int idx = heapSize;
            heap[idx] = new HeapNode(key, count);
            keyToHeapIndex.put(key, idx);
            heapSize++;
            siftUp(idx);
            return;
        }

        if (count > heap[0].count) {
            HeapNode evicted = heap[0];
            keyToHeapIndex.remove(evicted.key);
            heap[0] = new HeapNode(key, count);
            keyToHeapIndex.put(key, 0);
            siftDown(0);
        }
    }

    private void siftUp(int index) {
        while (index > 0) {
            int parent = (index - 1) >>> 1;
            if (heap[index].count < heap[parent].count) {
                swap(index, parent);
                index = parent;
            } else {
                break;
            }
        }
    }

    private void siftDown(int index) {
        int half = heapSize >>> 1;
        while (index < half) {
            int left = (index << 1) + 1;
            int right = left + 1;
            int smallest = left;
            if (right < heapSize && heap[right].count < heap[left].count) {
                smallest = right;
            }
            if (heap[smallest].count < heap[index].count) {
                swap(index, smallest);
                index = smallest;
            } else {
                break;
            }
        }
    }

    private void swap(int i, int j) {
        HeapNode tmp = heap[i];
        heap[i] = heap[j];
        heap[j] = tmp;
        keyToHeapIndex.put(heap[i].key, i);
        keyToHeapIndex.put(heap[j].key, j);
    }

    private double decayProbability(long count) {
        if (count < DECAY_TABLE_SIZE) {
            return decayProbTable[(int) count];
        }
        if (count >= decayCutoffCount) {
            return 0.0;
        }
        double prob = Math.pow(decayBase, -count);
        return prob < DECAY_PROB_EPSILON ? 0.0 : prob;
    }

    private double nextUniform() {
        long x = prngState;
        x ^= (x >>> 12);
        x ^= (x << 25);
        x ^= (x >>> 27);
        prngState = x;
        long mixed = x * 0x2545F4914F6CDD1DL;
        return (mixed >>> 11) * 0x1.0p-53;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static long saturatingAdd(long a, long b) {
        long sum = a + b;
        return sum < 0L ? Long.MAX_VALUE : sum;
    }

    private static final class HeapNode {
        private final String key;
        private long count;

        private HeapNode(String key, long count) {
            this.key = key;
            this.count = count;
        }
    }
}
