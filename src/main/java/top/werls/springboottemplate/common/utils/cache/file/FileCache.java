package top.werls.springboottemplate.common.utils.cache.file;

import top.werls.springboottemplate.common.utils.cache.impl.CacheObject;
import top.werls.springboottemplate.common.utils.cache.impl.CacheObjIterator;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 简单的文件缓存实现
 *
 * @author leejiawei
 * @since 2026/04/14
 */
public class FileCache<K extends Serializable, V extends Serializable> extends AbstractFileCache<K, V> {

    private final String cacheDir;
    private final Map<K, Long> keyToFileMap = new ConcurrentHashMap<>();

    public FileCache(String cacheDir, int capacity, long timeout) {
        this.cacheDir = cacheDir;
        this.capacity = capacity;
        this.timeout = timeout;
        try {
            Files.createDirectories(Paths.get(cacheDir));
        } catch (IOException e) {
            throw new RuntimeException("Failed to create cache directory", e);
        }
    }

    @Override
    public void put(K key, V object, long timeout) {
        if (isFull() && !containsKey(key)) {
            // 简单清理：清空
            clear();
        }
        CacheObject<K, V> co = new CacheObject<>(key, object, timeout);
        File file = getFile(key);
        try (ObjectOutputStream oos = new ObjectOutputStream(new FileOutputStream(file))) {
            oos.writeObject(co);
            keyToFileMap.put(key, System.currentTimeMillis());
        } catch (IOException e) {
            throw new RuntimeException("Failed to write cache to file", e);
        }
    }

    @Override
    public V get(K key) {
        File file = getFile(key);
        if (!file.exists()) {
            return null;
        }
        try (ObjectInputStream ois = new ObjectInputStream(new FileInputStream(file))) {
            CacheObject<K, V> co = (CacheObject<K, V>) ois.readObject();
            if (co.isExpired()) {
                remove(key);
                return null;
            }
            return co.getValue();
        } catch (IOException | ClassNotFoundException e) {
            remove(key);
            return null;
        }
    }

    @Override
    public void replace(K key, V object, long timeout) {
        put(key, object, timeout);
    }

    @Override
    public void remove(K key) {
        File file = getFile(key);
        if (file.exists()) {
            file.delete();
        }
        keyToFileMap.remove(key);
    }

    @Override
    public int size() {
        return keyToFileMap.size();
    }

    @Override
    public boolean containsKey(K key) {
        File file = getFile(key);
        if (!file.exists()) {
            keyToFileMap.remove(key);
            return false;
        }
        return true;
    }

    @Override
    public void clear() {
        File dir = new File(cacheDir);
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        keyToFileMap.clear();
    }

    @Override
    public Iterator<V> iterator() {
        throw new UnsupportedOperationException("FileCache does not support iteration of values directly");
    }

    @Override
    public Iterator<CacheObject<K, V>> cacheObjIterator() {
        throw new UnsupportedOperationException("FileCache does not support cacheObjIterator");
    }

    private File getFile(K key) {
        return new File(cacheDir, String.valueOf(key.hashCode()));
    }
}
