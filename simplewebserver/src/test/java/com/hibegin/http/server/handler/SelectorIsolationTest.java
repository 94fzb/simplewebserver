package com.hibegin.http.server.handler;

import com.hibegin.http.HttpMethod;
import com.hibegin.http.server.SimpleWebServer;
import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.api.HttpRequestListener;
import com.hibegin.http.server.api.HttpResponse;
import com.hibegin.http.server.config.ServerConfig;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class SelectorIsolationTest {

    @Test
    public void otherSocketsRespondDuringTunnelDecodeAndPeerDisconnect() throws Exception {
        ExecutorService decoders = Executors.newFixedThreadPool(2);
        CountDownLatch connected = new CountDownLatch(1);
        CountDownLatch decoding = new CountDownLatch(1);
        CountDownLatch resumeDecode = new CountDownLatch(1);
        CountDownLatch destroying = new CountDownLatch(1);
        CountDownLatch resumeDestroy = new CountDownLatch(1);
        CountDownLatch destroyed = new CountDownLatch(1);
        AtomicReference<Thread> cleanup = new AtomicReference<>();
        AtomicInteger destroyCount = new AtomicInteger();
        ServerConfig config = new ServerConfig().setDisableSavePidFile(true).setDisablePrintWebServerInfo(true)
                .setDisableSession(true).setDecodeExecutor(decoders).setRequestExecutor(Runnable::run);
        config.setHttpRequestDecodeListener((request, bytes) -> {
            decoding.countDown();
            awaitRelease(resumeDecode);
        });
        config.addRequestListener(new HttpRequestListener() {
            @Override
            public void onCreate(HttpRequest request, HttpResponse response) {
                if (request.getMethod() == HttpMethod.CONNECT) {
                    connected.countDown();
                } else {
                    response.renderText("healthy");
                }
            }

            @Override
            public void onDestroy(HttpRequest request, HttpResponse response) {
                if (request.getMethod() == HttpMethod.CONNECT) {
                    destroyCount.incrementAndGet();
                    cleanup.set(Thread.currentThread());
                    destroying.countDown();
                    awaitRelease(resumeDestroy);
                    destroyed.countDown();
                }
            }
        });

        SimpleWebServer server = new SimpleWebServer(config, null, null);
        assertTrue(server.create("127.0.0.1", 0));
        Thread selector = new Thread(server::listen, "test-selector");
        selector.start();
        try {
            try (Socket tunnel = new Socket("127.0.0.1", server.getPort())) {
                send(tunnel, "CONNECT example.test:443 HTTP/1.1\r\nHost: example.test:443\r\n\r\n");
                assertTrue(connected.await(3, TimeUnit.SECONDS));
                send(tunnel, "first");
                assertTrue(decoding.await(3, TimeUnit.SECONDS));
                send(tunnel, "second");
                assertHealthy(server);
            }
            // A blocked upstream write may only unblock when onDestroy closes the upstream.
            assertTrue(destroying.await(3, TimeUnit.SECONDS));
            assertHealthy(server);
            assertNotSame(selector, cleanup.get());
            resumeDestroy.countDown();
            assertTrue(destroyed.await(3, TimeUnit.SECONDS));
        } finally {
            resumeDestroy.countDown();
            resumeDecode.countDown();
            server.destroy("test complete");
            selector.join(3000);
            decoders.shutdown();
            assertTrue(decoders.awaitTermination(3, TimeUnit.SECONDS));
        }
        assertFalse(selector.isAlive());
        assertEquals(1, destroyCount.get());
        assertTrue(server.getApplicationContext().getHttpDeCoderMap().isEmpty());
        assertTrue(server.getCheckRequestRunnable().getChannelHttpRequestHandlerThreadMap().isEmpty());
        assertTrue(config.getHybridStorage().getStorageSizeInfoMap().isEmpty());
    }

    private static void assertHealthy(SimpleWebServer server) throws Exception {
        try (Socket health = new Socket("127.0.0.1", server.getPort())) {
            health.setSoTimeout(2000);
            send(health, "GET /health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
            BufferedReader input = new BufferedReader(new InputStreamReader(health.getInputStream(), StandardCharsets.US_ASCII));
            assertEquals("HTTP/1.1 200 OK", input.readLine());
        }
    }

    private static void send(Socket socket, String text) throws Exception {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.US_ASCII));
    }

    private static void awaitRelease(CountDownLatch latch) {
        try {
            assertTrue("Callback never released", latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
