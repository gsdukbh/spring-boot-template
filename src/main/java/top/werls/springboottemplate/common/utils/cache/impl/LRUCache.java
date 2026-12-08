package top.werls.springboottemplate.common.utils.cache.impl;

import java.io.Serial;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * LRU (Least Recently Used) 淘汰算法缓存
 *
 * @author leejiawei
 * @since 2026/04/14
 */
public class LRUCache<K, V> extends AbstractCache<K, V> {
    @Serial
    private static final long serialVersionUID = 1L;

    public LRUCache(int capacity) {
        this(capacity, 0);
    }

    public LRUCache(int capacity, long timeout) {
        this.capacity = capacity;
        this.timeout = timeout;
        // 使用 LinkedHashMap 的 accessOrder 特性实现 LRU
        this.cacheMap = new LinkedHashMap<>(capacity, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, CacheObject<K, V>> eldest) {
                // 如果容量超标，则移除最久未使用的条目
                boolean isFull = LRUCache.this.capacity > 0 && size() > LRUCache.this.capacity;
                if (isFull) {
                    onRemove(eldest.getKey(), eldest.getValue().getValue());
                }
                return isFull;
            }
        };
    }

    @Override
    public V get(K key) {
        // LinkedHashMap 在 get 时会自动更新访问顺序（如果 accessOrder 为 true）
        // 但我们需要手动处理过期逻辑，AbstractCache.get 已经处理了过期移除
        return super.get(key);
    }

    @Override
    public void put(K key, V object, long timeout) {
        CacheObject<K, V> cc = new CacheObject<>(key, object, timeout);
        if (timeout != 0) {
            existCustomTimeout = true;
        }
        // LRU 淘汰在 LinkedHashMap.removeEldestEntry 中处理，不需要 AbstractCache 的 clear()
        cacheMap.put(key, cc);
    }
}
