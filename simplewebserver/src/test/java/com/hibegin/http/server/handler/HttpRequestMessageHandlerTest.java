package com.hibegin.http.server.handler;

import com.hibegin.common.HybridStorage;
import com.hibegin.common.Storable;
import com.hibegin.common.io.handler.PlainReadWriteSelectorHandler;
import com.hibegin.http.server.ApplicationContext;
import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.api.HttpRequestListener;
import com.hibegin.http.server.api.HttpResponse;
import com.hibegin.http.server.config.RequestConfig;
import com.hibegin.http.server.config.ResponseConfig;
import com.hibegin.http.server.config.ServerConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class HttpRequestMessageHandlerTest {
    private static final String CONNECT_HEADERS = "CONNECT example.test:443 HTTP/1.1\r\nHost: example.test:443\r\n\r\n";

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();
    private final ServerConfig config = new ServerConfig();
    private final Queue<Runnable> workers = new ArrayDeque<>();
    private SocketChannel client;
    private SocketChannel socket;
    private Selector selector;
    private HttpRequestMessageHandler handler;
    private ApplicationContext context;
    private String oldTempPath;

    @Before
    public void open() throws Exception {
        oldTempPath = System.getProperty("sws.temp.path");
        System.setProperty("sws.temp.path", temp.getRoot().getPath());
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            client = SocketChannel.open(listener.getLocalAddress());
            client.socket().setSoTimeout(3000);
            socket = listener.accept();
        }
        selector = Selector.open();
        config.setPort(socket.socket().getLocalPort()).setDecodeExecutor(workers::add);
        config.setHybridStorage(new HybridStorage(0, temp.getRoot().getPath()));
        context = new ApplicationContext(config);
        context.init();
        RequestConfig requests = new RequestConfig();
        requests.setMaxRequestBodySize(1024);
        handler = new HttpRequestMessageHandler(context,
                channel -> new PlainReadWriteSelectorHandler(selector, channel), requests, new ResponseConfig());
    }

    @After
    public void close() throws Exception {
        if (oldTempPath == null) {
            System.clearProperty("sws.temp.path");
        } else {
            System.setProperty("sws.temp.path", oldTempPath);
        }
        socket.close();
        client.close();
        selector.close();
    }

    private void read(String bytes) throws Exception {
        ByteBuffer buffer = StandardCharsets.US_ASCII.encode(bytes);
        while (buffer.hasRemaining()) {
            client.write(buffer);
        }
        handler.doRead(socket, null);
    }

    @Test
    public void queuedEventKeepsItsNameWhenSpilledToDisk() throws Exception {
        byte[] data = {1, 2, 3};
        RequestEventStorable event = new RequestEventStorable(config.getPort(), data);
        String name = event.getTempFileName();
        assertTrue(name.endsWith(".tmp." + config.getPort()));
        assertNotEquals(name, new RequestEventStorable(config.getPort(), data).getTempFileName());
        assertEquals("custom", new RequestEventStorable(data, "custom").getTempFileName());
        HybridStorage storage = config.getHybridStorage();
        String key = storage.put(event);
        assertEquals(name, storage.getTempFileName(key));
        assertEquals(name, event.getFile().getName());
        RequestEvent restored = storage.getAndRemove(key);
        assertArrayEquals(data, restored.getRequestBody());
        assertEquals(0, temp.getRoot().list().length);
    }

    @Test
    public void oneWorkerDecodesQueuedFragmentsInOrderAndCanBeScheduledAgain() throws Exception {
        List<String> uris = new ArrayList<>();
        List<String> destroyed = new ArrayList<>();
        config.addRequestListener(new HttpRequestListener() {
            @Override
            public void onDestroy(HttpRequest request, HttpResponse response) {
                destroyed.add(request.getUri());
            }
        });
        config.setRequestExecutor(task -> {
            uris.add(((HttpRequestHandlerRunnable) task).getRequest().getUri());
            task.run();
        });
        read("POST /one HTTP/1.1\r\n");
        read("Host: localhost\r\nContent-Length: 4\r\n\r\nabcdGET /two HTTP/1.1\r\nHost: localhost\r\n\r\n");
        read("GET /three HTTP/1.1\r\nHost: localhost\r\n\r\n");
        assertEquals(1, workers.size());
        workers.remove().run();
        assertEquals(Arrays.asList("/one", "/two", "/three"), uris);
        read("GET /four HTTP/1.1\r\nHost: localhost\r\n\r\n");
        assertEquals(1, workers.size());
        workers.remove().run();
        assertEquals(Arrays.asList("/one", "/two", "/three", "/four"), uris);
        assertEquals(Arrays.asList("/one", "/two", "/three"), destroyed);
        socket.close();
        context.getCheckRequestRunnable().run();
        context.getCheckRequestRunnable().closeConnections();
        assertEquals(uris, destroyed);
        assertEquals(0, temp.getRoot().list().length);
    }

    private static void blockUntilReleased(CountDownLatch entered, CountDownLatch resume) {
        entered.countDown();
        try {
            assertTrue("Operation was never released", resume.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    public void blockedTunnelDoesNotStopSelectorReadsOrReorderData() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        List<String> chunks = new ArrayList<>();
        config.setRequestExecutor(Runnable::run);
        config.setHttpRequestDecodeListener((request, bytes) -> {
            chunks.add(new String(bytes, StandardCharsets.US_ASCII));
            blockUntilReleased(entered, resume);
        });
        try {
            read(CONNECT_HEADERS);
            workers.remove().run();
            read("first");
            Future<?> worker = pool.submit(workers.remove());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            // The selector must be able to return from doRead and serve other sockets.
            pool.submit(() -> {
                read("second");
                return null;
            }).get(2, TimeUnit.SECONDS);
            assertTrue(workers.isEmpty());
            resume.countDown();
            worker.get(3, TimeUnit.SECONDS);
            assertEquals(Arrays.asList("first", "second"), chunks);
        } finally {
            resume.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
            context.getCheckRequestRunnable().closeConnections();
        }
        assertEquals(0, temp.getRoot().list().length);
    }

    @Test
    public void closeWhileWritingATunnelReleasesResourcesOnce() throws Exception {
        closeDuringDecode(false);
    }

    @Test
    public void closeDuringInitialConnectBodyCannotDispatchALateRequest() throws Exception {
        closeDuringDecode(true);
    }

    private void closeDuringDecode(boolean coalesced) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger destroyed = new AtomicInteger();
        AtomicInteger dispatched = new AtomicInteger();
        config.setRequestExecutor(task -> dispatched.incrementAndGet());
        config.addRequestListener(new HttpRequestListener() {
            @Override
            public void onDestroy(HttpRequest request, HttpResponse response) {
                destroyed.incrementAndGet();
            }
        });
        config.setHttpRequestDecodeListener((request, bytes) -> blockUntilReleased(entered, resume));
        try {
            if (!coalesced) {
                handler.addBytesToQueue(null, socket, CONNECT_HEADERS.getBytes(StandardCharsets.US_ASCII), false);
                workers.remove().run();
            }
            String first = coalesced ? CONNECT_HEADERS + "first" : "first";
            handler.addBytesToQueue(null, socket, first.getBytes(StandardCharsets.US_ASCII), false);
            handler.addBytesToQueue(null, socket, new byte[]{1}, false);
            Future<?> worker = pool.submit(workers.remove());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            pool.submit(context.getCheckRequestRunnable()::closeConnections).get(2, TimeUnit.SECONDS);
            assertFalse(socket.isOpen());
            assertTrue(config.getHybridStorage().getStorageSizeInfoMap().isEmpty());
            if (!coalesced) {
                assertEquals(1, destroyed.get());
            }
            resume.countDown();
            worker.get(3, TimeUnit.SECONDS);
            assertEquals(coalesced ? 0 : 1, dispatched.get());
            assertEquals(1, destroyed.get());
            assertEquals(0, temp.getRoot().list().length);
        } finally {
            resume.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    @Test
    public void closeFromBodyCallbackDiscardsPipelinedBytes() throws Exception {
        config.setRequestExecutor(task -> fail("Request dispatched after close"));
        config.setHttpRequestDecodeListener((request, bytes) -> context.getCheckRequestRunnable().closeConnections());
        String input = "POST /one HTTP/1.1\r\nHost: localhost\r\nContent-Length: 4\r\n\r\n"
                + "bodyGET /two HTTP/1.1\r\nHost: localhost\r\n\r\n";
        handler.addBytesToQueue(null, socket, input.getBytes(StandardCharsets.US_ASCII), false);
        workers.remove().run();

        assertFalse(socket.isOpen());
        assertTrue(workers.isEmpty());
        assertTrue(config.getHybridStorage().getStorageSizeInfoMap().isEmpty());
        assertEquals(0, temp.getRoot().list().length);
    }

    @Test
    public void decodeRejectionClosesSocketAndReleasesStoredEvent() throws Exception {
        read("POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: 4\r\n\r\nab");
        workers.remove().run();
        assertEquals(1, temp.getRoot().list().length);
        config.setDecodeExecutor(task -> { throw new RejectedExecutionException(); });
        read("cd");
        assertEquals(-1, client.socket().getInputStream().read());
        assertFalse(socket.isOpen());
        // This fixture drives the server's periodic checker manually.
        context.getCheckRequestRunnable().run();
        assertTrue(context.getHttpDeCoderMap().isEmpty());
        assertTrue(config.getHybridStorage().getStorageSizeInfoMap().isEmpty());
        assertEquals(0, temp.getRoot().list().length);
    }

    @Test
    public void slowerFirstPublicationPreservesOrder() throws Exception {
        publishWhileBlocked(false);
    }

    @Test
    public void closeReclaimsBothPublishedAndInFlightStorage() throws Exception {
        publishWhileBlocked(true);
    }

    private void publishWhileBlocked(boolean close) throws Exception {
        CountDownLatch storing = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        config.setHybridStorage(new HybridStorage(0, temp.getRoot().getPath()) {
            @Override
            public String put(Storable<?> item) throws Exception {
                if (writes.incrementAndGet() == 1) {
                    blockUntilReleased(storing, resume);
                }
                return super.put(item);
            }
        });
        List<String> uris = new ArrayList<>();
        config.setRequestExecutor(task -> {
            uris.add(((HttpRequestHandlerRunnable) task).getRequest().getUri());
            task.run();
        });
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = pool.submit(() -> {
                try {
                    read("GET /first HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    return true;
                } catch (IOException e) {
                    if (socket.isOpen()) {
                        throw e;
                    }
                    return false;
                }
            });
            assertTrue(storing.await(3, TimeUnit.SECONDS));
            pool.submit(() -> {
                read("GET /second HTTP/1.1\r\nHost: localhost\r\n\r\n");
                return null;
            }).get(2, TimeUnit.SECONDS);
            assertTrue(workers.isEmpty());
            if (close) {
                pool.submit(context.getCheckRequestRunnable()::closeConnections).get(2, TimeUnit.SECONDS);
                assertFalse(socket.isOpen());
            }
            resume.countDown();
            assertEquals(!close, first.get(3, TimeUnit.SECONDS));
            if (!close) {
                assertEquals(1, workers.size());
                workers.remove().run();
                assertEquals(Arrays.asList("/first", "/second"), uris);
            }
            assertTrue(workers.isEmpty());
            assertTrue(config.getHybridStorage().getStorageSizeInfoMap().isEmpty());
            assertEquals(0, temp.getRoot().list().length);
        } finally {
            resume.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
            context.getCheckRequestRunnable().closeConnections();
        }
    }

    @Test
    public void rejectedTunnelInputLeavesDestructionToCheckerExactlyOnce() throws Exception {
        AtomicInteger destroyed = new AtomicInteger();
        config.setRequestExecutor(Runnable::run);
        config.addRequestListener(new HttpRequestListener() {
            @Override
            public void onDestroy(HttpRequest request, HttpResponse response) {
                destroyed.incrementAndGet();
            }
        });
        read(CONNECT_HEADERS);
        workers.remove().run();
        config.setDecodeExecutor(task -> { throw new RejectedExecutionException(); });
        read("data");
        assertFalse(socket.isOpen());
        assertEquals(0, destroyed.get());
        context.getCheckRequestRunnable().run();
        context.getCheckRequestRunnable().closeConnections();
        assertEquals(1, destroyed.get());
        assertTrue(context.getHttpDeCoderMap().isEmpty());
        assertTrue(context.getCheckRequestRunnable().getChannelHttpRequestHandlerThreadMap().isEmpty());
        assertEquals(0, temp.getRoot().list().length);
    }

    @Test
    public void requestRejectionSends503AndDiscardsQueuedInput() throws Exception {
        config.setRequestExecutor(task -> { throw new RejectedExecutionException(); });
        read("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n");
        read("GET /next HTTP/1.1\r\nHost: localhost\r\n\r\n");
        workers.remove().run();
        BufferedReader response = new BufferedReader(new InputStreamReader(client.socket().getInputStream(), StandardCharsets.US_ASCII));
        assertEquals("HTTP/1.1 503 Service Unavailable", response.readLine());
        assertTrue(response.lines().anyMatch("Connection: close"::equalsIgnoreCase));
        assertFalse(socket.isOpen());
        assertTrue(context.getCheckRequestRunnable().getChannelHttpRequestHandlerThreadMap().isEmpty());
        assertEquals(0, temp.getRoot().list().length);
    }
}
