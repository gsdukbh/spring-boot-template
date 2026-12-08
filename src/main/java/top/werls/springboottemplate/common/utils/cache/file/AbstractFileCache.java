package top.werls.springboottemplate.common.utils.cache.file;


import top.werls.springboottemplate.common.utils.cache.Cache;

import top.werls.springboottemplate.common.utils.cache.impl.CacheObject;

import java.io.Serial;
import java.util.Iterator;

/**
 * @author leejiawei
 * @version TODO
 * @since on  2021/9/30
 */
public abstract class AbstractFileCache<K, V> implements Cache<K, V> {

    @Serial
    private static final long serialVersionUID = -1829581809413030473L;

    protected long timeout;
    protected int capacity;

    @Override
    public int capacity() {
        return capacity;
    }

    @Override
    public long timeout() {
        return timeout;
    }

    @Override
    public boolean isFull() {
        return capacity > 0 && size() >= capacity;
    }

    @Override
    public boolean isEmpty() {
        return size() == 0;
    }

    @Override
    public void put(K key, V object) {
        put(key, object, timeout);
    }
}
