package com.hibegin.common;

import com.hibegin.common.util.EnvKit;
import com.hibegin.common.util.LoggerUtil;

import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * The map owns one reference to each entry. Detaching a key transfers that
 * reference to the remover. Readers already using it finish independently.
 * The inherited lock API remains for compatibility, storage never takes it.
 */
public class HybridStorage extends BaseLockObject {

    private static final Logger LOGGER = LoggerUtil.getLogger(HybridStorage.class);
    private final Map<String, Entry> storage = new ConcurrentHashMap<>();
    private final long memoryThreshold; // 内存大小阈值（字节）
    private final String storageDir; // 文件存储目录
    private final AtomicLong keyGenerator = new AtomicLong(0);
    private final AtomicLong memoryUsage = new AtomicLong();

    public HybridStorage(long memoryThreshold, String storageDir) {
        this.memoryThreshold = memoryThreshold;
        this.storageDir = storageDir;
        new File(storageDir).mkdirs(); // 确保目录存在
    }

    public Map<String, Long> getStorageSizeInfoMap() {
        Map<String, Long> storageSizeInfoMap = new HashMap<>();
        storage.entrySet().forEach((e -> {
            storageSizeInfoMap.put(e.getKey(), e.getValue().length);
        }));
        return storageSizeInfoMap.entrySet()
                .stream()
                .sorted((entry1, entry2) -> entry2.getValue().compareTo(entry1.getValue())) // 从大到小排序
                .collect(
                        LinkedHashMap::new, // 结果存放到 LinkedHashMap，保证顺序
                        (m, entry) -> m.put(entry.getKey(), entry.getValue()), // 添加元素
                        Map::putAll // 合并元素
                );
    }

    public long getMemoryThreshold() {
        return memoryThreshold;
    }

    public long getMemoryUsage() {
        return memoryUsage.get();
    }

    public String put(Storable<?> storable) throws Exception {
        long length = storable.length();
        boolean inMemory = storable.isInMemory();
        if (inMemory && !reserve(length)) {
            return putToDisk(storable);
        }
        return doPut(new Entry(storable, length, inMemory));
    }

    // Concurrent producers must not each admit a fragment against the same free space.
    private boolean reserve(long length) {
        long used;
        do {
            used = memoryUsage.get();
            if (length > memoryThreshold - used) return false;
        } while (!memoryUsage.compareAndSet(used, used + length));
        return true;
    }

    private String doPut(Entry entry) {
        String key = Long.toString(keyGenerator.incrementAndGet());
        storage.put(key, entry);
        return key;
    }

    public String putToDisk(Storable<?> storable) throws Exception {
        storable.saveToDisk(storageDir);
        if (EnvKit.isDevMode()) {
            File tempFile = storable.getFile();
            String fileInfo = Objects.nonNull(tempFile) ? tempFile.toString() : "unknown";
            LOGGER.warning("HybridStorage put " + storable.getClass().getSimpleName() + " temp file:" + fileInfo + " -> to disk ...");
        }
        Entry entry = new Entry(storable, storable.length(), storable.isInMemory());
        if (entry.inMemory) memoryUsage.addAndGet(entry.length);
        return doPut(entry);
    }

    private Entry acquire(String key) {
        Entry entry = storage.get(key);
        if (entry == null || !entry.retain()) return null;
        // A consuming read may have detached the entry between lookup and retain.
        if (storage.get(key) == entry) return entry;
        entry.release();
        return null;
    }

    @SuppressWarnings("unchecked")
    public <T> T get(String key) throws Exception {
        Entry entry = acquire(key);
        if (entry == null) return null;
        try {
            return (T) entry.read();
        } finally {
            entry.release();
        }
    }

    public String getTempFileName(String key) {
        Entry entry = acquire(key);
        if (entry == null) return null;
        try {
            return entry.value.getTempFileName();
        } finally {
            entry.release();
        }
    }

    /** The caller must close the stream to release its reference to the backing file. */
    public InputStream getInputStream(String key) throws Exception {
        Entry entry = acquire(key);
        if (entry == null) return null;
        boolean opened = false;
        try {
            InputStream input = entry.value.getInputStream();
            if (input == null) return null;
            InputStream stream = new FilterInputStream(input) {
                private final AtomicBoolean closed = new AtomicBoolean();

                @Override
                public void close() throws IOException {
                    if (!closed.compareAndSet(false, true)) return;
                    try {
                        super.close();
                    } finally {
                        entry.release();
                    }
                }
            };
            opened = true;
            return stream;
        } finally {
            if (!opened) entry.release();
        }
    }

    public long getLengthByKey(String key) {
        Entry entry = key == null ? null : storage.get(key);
        return entry == null ? 0 : entry.length;
    }

    public void remove(String key) {
        Entry entry = key == null ? null : detach(key);
        if (entry != null) entry.release();
    }

    private Entry detach(String key) {
        Entry entry = storage.remove(key);
        if (entry != null) entry.detach();
        return entry;
    }

    @SuppressWarnings("unchecked")
    public <T> T getAndRemove(String key) throws Exception {
        Entry entry = detach(key);
        if (entry == null) return null;
        try {
            // Usually there are no other readers. Avoid allocating a shared load on this path.
            return (T) (entry.owners.get() == 1 ? entry.value.getData() : entry.read());
        } finally {
            entry.release();
        }
    }

    public void clear() {
        storage.keySet().forEach(this::remove);
    }

    private final class Entry {
        final Storable<?> value;
        final AtomicInteger owners = new AtomicInteger(1);
        final AtomicReference<FutureTask<Object>> loading = new AtomicReference<>();
        volatile long length;
        volatile boolean inMemory;
        private boolean detached;

        Entry(Storable<?> value, long length, boolean inMemory) {
            this.value = value;
            this.length = length;
            this.inMemory = inMemory;
        }

        // A disk read can finish after removal. Only account for bytes while
        // this key is attached, and keep all storage I/O outside the monitor.
        private void refreshSize() {
            long size = value.length();
            boolean loaded = value.isInMemory();
            synchronized (this) {
                length = size;
                inMemory = loaded;
                if (!detached && loaded) memoryUsage.addAndGet(size);
            }
        }

        synchronized void detach() {
            detached = true;
            if (inMemory) memoryUsage.addAndGet(-length);
        }

        boolean retain() {
            int count;
            do {
                count = owners.get();
                if (count == 0) return false;
            } while (!owners.compareAndSet(count, count + 1));
            return true;
        }

        void release() {
            if (owners.decrementAndGet() == 0) value.clear();
        }

        // AbstractStorable lazily restores its in-memory data. Only overlapping
        // reads of this key share the load. A failed load is eligible for retry.
        Object read() throws Exception {
            FutureTask<Object> task;
            while ((task = loading.get()) == null) {
                task = new FutureTask<>(() -> {
                    Object result = value.getData();
                    if (!inMemory) refreshSize();
                    return result;
                });
                if (loading.compareAndSet(null, task)) {
                    try {
                        task.run();
                    } finally {
                        loading.set(null);
                    }
                    break;
                }
            }
            try {
                return task.get();
            } catch (ExecutionException failure) {
                Throwable cause = failure.getCause();
                if (cause instanceof Error) throw (Error) cause;
                throw (Exception) cause;
            }
        }
    }
}
