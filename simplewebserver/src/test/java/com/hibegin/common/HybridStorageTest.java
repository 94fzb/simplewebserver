package com.hibegin.common;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class HybridStorageTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void consumingAFileDoesNotLockOtherEntriesOrClearItTwice() throws Exception {
        HybridStorage storage = new HybridStorage(Long.MAX_VALUE, temp.getRoot().getPath());
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger clears = new AtomicInteger();
        String key = storage.putToDisk(new Bytes("slow") {
            @Override
            public byte[] getData() throws Exception {
                reading.countDown();
                assertTrue(resume.await(10, TimeUnit.SECONDS));
                return super.getData();
            }

            @Override
            public void clear() {
                clears.incrementAndGet();
                super.clear();
            }
        });
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<byte[]> first = pool.submit(() -> storage.getAndRemove(key));
            assertTrue(reading.await(3, TimeUnit.SECONDS));
            pool.submit(() -> {
                storage.remove(key);
                String other = storage.put(new Bytes("other"));
                assertArrayEquals(new byte[]{1}, storage.getAndRemove(other));
                return null;
            }).get(2, TimeUnit.SECONDS);
            assertEquals(0, clears.get());
            resume.countDown();
            assertArrayEquals(new byte[]{1}, first.get(3, TimeUnit.SECONDS));
            assertEquals(1, clears.get());
            assertTrue(storage.getStorageSizeInfoMap().isEmpty());
            assertEquals(0, temp.getRoot().list().length);
        } finally {
            resume.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    private static class Bytes extends AbstractStorable<byte[]> {
        Bytes(String name) {
            super(new byte[]{1}, name);
        }

        @Override
        protected long getDataSize(byte[] data) {
            return data.length;
        }

        @Override
        protected File serializeToFile(byte[] data, String filePath) throws Exception {
            return Files.write(new File(filePath, tempFileName).toPath(), data).toFile();
        }

        @Override
        protected byte[] deserialize(byte[] bytes) {
            return bytes;
        }
    }
}
