package com.hibegin.common;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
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
    public void concurrentPutsShareTheBudgetAndConsumptionReleasesIt() throws Exception {
        HybridStorage storage = new HybridStorage(3, temp.getRoot().getPath());
        int writers = 8;
        CountDownLatch ready = new CountDownLatch(writers);
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        List<Future<String>> keys = new ArrayList<>();
        try {
            for (int i = 0; i < writers; i++) {
                Bytes bytes = new Bytes("item-" + i) {
                    @Override
                    public long length() {
                        // Force all writers to be inside put before any can publish a key.
                        ready.countDown();
                        try {
                            assertTrue(ready.await(3, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(e);
                        }
                        return super.length();
                    }
                };
                keys.add(pool.submit(() -> storage.put(bytes)));
            }
            for (Future<String> key : keys) key.get(5, TimeUnit.SECONDS);
            assertEquals(3, storage.getMemoryUsage());
            assertEquals(5, temp.getRoot().list().length);
            for (Future<String> key : keys) {
                assertArrayEquals(new byte[]{1}, storage.getAndRemove(key.get()));
            }
            assertEquals(0, storage.getMemoryUsage());
            assertEquals(0, temp.getRoot().list().length);
            storage.put(new Bytes("reuse"));
            assertEquals(1, storage.getMemoryUsage());
            storage.clear();
            assertEquals(0, storage.getMemoryUsage());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
            storage.clear();
        }
    }

    @Test
    public void restoredDataCountsOnceAtItsInMemorySize() throws Exception {
        HybridStorage storage = new HybridStorage(2, temp.getRoot().getPath());
        String key = storage.putToDisk(new Bytes("compressed") {
            @Override
            protected byte[] deserialize(byte[] bytes) {
                return new byte[]{1, 2};
            }
        });
        assertEquals(0, storage.getMemoryUsage());
        assertArrayEquals(new byte[]{1, 2}, storage.get(key));
        assertArrayEquals(new byte[]{1, 2}, storage.get(key));
        assertEquals(2, storage.getMemoryUsage());
        Bytes overflow = new Bytes("overflow");
        storage.put(overflow);
        assertFalse(overflow.isInMemory());
        storage.remove(key);
        storage.remove(key);
        assertEquals(0, storage.getMemoryUsage());
        storage.clear();
        assertEquals(0, temp.getRoot().list().length);
    }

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

    @Test
    public void slowReadDoesNotBlockOtherKeysOrAllowPrematureDeletion() throws Exception {
        HybridStorage storage = new HybridStorage(0, temp.getRoot().getPath());
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger clears = new AtomicInteger();
        Bytes slow = new Bytes("slow") {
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
        };
        String key = storage.put(slow);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<byte[]> first = pool.submit(() -> storage.get(key));
            assertTrue(reading.await(3, TimeUnit.SECONDS));
            pool.submit(() -> {
                String other = storage.put(new Bytes("other"));
                assertArrayEquals(new byte[]{1}, storage.get(other));
                assertArrayEquals(new byte[]{1}, storage.getAndRemove(other));
                storage.remove(key);
                assertNull(storage.get(key));
                storage.clear();
                return null;
            }).get(2, TimeUnit.SECONDS);
            assertEquals(0, clears.get());
            assertTrue(slow.getFile().exists());
            resume.countDown();
            assertArrayEquals(new byte[]{1}, first.get(3, TimeUnit.SECONDS));
            assertEquals(1, clears.get());
            assertEquals(0, storage.getMemoryUsage());
            assertEquals(0, temp.getRoot().list().length);
        } finally {
            resume.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
            storage.clear();
        }
    }

    @Test
    public void blockedStreamOpenDoesNotDelayOtherKeysAndStreamOwnsFileUntilClose() throws Exception {
        HybridStorage storage = new HybridStorage(0, temp.getRoot().getPath());
        CountDownLatch opening = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger clears = new AtomicInteger();
        byte[] payload = new byte[]{3, 1, 4};
        String key = storage.put(new ByteStorable(payload, "upload") {
            @Override
            public InputStream getInputStream() throws IOException {
                opening.countDown();
                try {
                    assertTrue(resume.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                return super.getInputStream();
            }

            @Override
            public void clear() {
                clears.incrementAndGet();
                super.clear();
            }
        });
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<InputStream> first = pool.submit(() -> storage.getInputStream(key));
            assertTrue(opening.await(3, TimeUnit.SECONDS));
            pool.submit(() -> {
                String other = storage.put(new Bytes("another"));
                assertArrayEquals(new byte[]{1}, storage.getAndRemove(other));
                storage.clear();
                return null;
            }).get(2, TimeUnit.SECONDS);
            assertNull(storage.getInputStream(key));
            resume.countDown();
            InputStream input = first.get(3, TimeUnit.SECONDS);
            try (InputStream stream = input) {
                assertEquals(0, clears.get());
                for (byte b : payload) assertEquals(b, stream.read());
                assertEquals(-1, stream.read());
            }
            input.close();
            assertEquals(1, clears.get());
            assertEquals(0, temp.getRoot().list().length);
        } finally {
            resume.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
            storage.clear();
        }
    }

    @Test
    public void consumingAnActiveReadDetachesImmediatelyAndClearsOnce() throws Exception {
        HybridStorage storage = new HybridStorage(0, temp.getRoot().getPath());
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger restores = new AtomicInteger();
        AtomicInteger clears = new AtomicInteger();
        String key = storage.put(new Bytes("shared") {
            @Override
            protected byte[] deserialize(byte[] bytes) {
                restores.incrementAndGet();
                reading.countDown();
                try {
                    assertTrue(resume.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return bytes;
            }

            @Override
            public void clear() {
                clears.incrementAndGet();
                super.clear();
            }
        });
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<byte[]> reader = pool.submit(() -> storage.get(key));
            assertTrue(reading.await(3, TimeUnit.SECONDS));
            Future<byte[]> consumer = pool.submit(() -> storage.getAndRemove(key));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (storage.getLengthByKey(key) != 0 && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertEquals(0, storage.getLengthByKey(key));
            assertFalse(consumer.isDone());
            assertNull(storage.getAndRemove(key));
            assertEquals(0, clears.get());
            resume.countDown();
            assertArrayEquals(new byte[]{1}, reader.get(3, TimeUnit.SECONDS));
            assertArrayEquals(new byte[]{1}, consumer.get(3, TimeUnit.SECONDS));
            assertEquals(1, restores.get());
            assertEquals(1, clears.get());
            assertEquals(0, storage.getMemoryUsage());
            assertEquals(0, temp.getRoot().list().length);
        } finally {
            resume.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
            storage.clear();
        }
    }

    @Test
    public void failedReadCanRetryAndFailedOpenDoesNotKeepTheFileAlive() throws Exception {
        HybridStorage storage = new HybridStorage(0, temp.getRoot().getPath());
        IOException failure = new IOException("test failure");
        String key = storage.put(new Bytes("retry") {
            private boolean fail = true;

            @Override
            public byte[] getData() throws Exception {
                if (fail) {
                    fail = false;
                    throw failure;
                }
                return super.getData();
            }

            @Override
            public InputStream getInputStream() throws IOException {
                throw failure;
            }
        });
        assertSame(failure, assertThrows(IOException.class, () -> storage.get(key)));
        assertSame(failure, assertThrows(IOException.class, () -> storage.getInputStream(key)));
        assertEquals(0, storage.getMemoryUsage());
        assertArrayEquals(new byte[]{1}, storage.get(key));
        assertEquals(1, storage.getMemoryUsage());
        storage.remove(key);
        assertEquals(0, storage.getMemoryUsage());
        assertEquals(0, temp.getRoot().list().length);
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
