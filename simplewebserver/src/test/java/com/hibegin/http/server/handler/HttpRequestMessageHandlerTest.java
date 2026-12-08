package com.hibegin.http.server.handler;

import com.hibegin.common.HybridStorage;
import com.hibegin.common.io.handler.PlainReadWriteSelectorHandler;
import com.hibegin.http.server.ApplicationContext;
import com.hibegin.http.server.config.RequestConfig;
import com.hibegin.http.server.config.ResponseConfig;
import com.hibegin.http.server.config.ServerConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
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
import java.util.concurrent.RejectedExecutionException;

import static org.junit.Assert.*;

public class HttpRequestMessageHandlerTest {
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
    public void oneWorkerDecodesQueuedFragmentsInOrderAndCanBeScheduledAgain() throws Exception {
        List<String> uris = new ArrayList<>();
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
        assertTrue(config.getHybridStorage().getStorageSizeInfoMap().isEmpty());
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
