package com.hibegin.http.server.handler;

import com.hibegin.common.io.handler.ConnectionHandler;
import com.hibegin.common.util.IOUtil;
import com.hibegin.http.server.SimpleWebServer;
import com.hibegin.http.server.config.RequestConfig;
import com.hibegin.http.server.config.ServerConfig;
import com.hibegin.http.server.web.Controller;
import com.hibegin.http.server.web.MethodInterceptor;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.Executor;

import static org.junit.Assert.*;

public class HttpConnectionTest {

    private final MemoryConnectionHandler connectionHandler = new MemoryConnectionHandler();
    private SimpleWebServer server;

    @After
    public void closeServer() {
        if (server != null) {
            server.destroy("test complete");
        }
    }

    @Test
    public void runsControllersInOrderWithoutOpeningAListener() throws Exception {
        Queue<Runnable> requests = new ArrayDeque<>();
        try (HttpConnection connection = open(requests::add)) {
            receive(connection, "POST /echo HTTP/1.1\r\nHost: local");
            receive(connection, "host\r\nContent-Length: 5\r\n\r\nhe");
            assertTrue(requests.isEmpty());

            receive(connection, "lloGET /peer HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
            assertEquals(1, requests.size());
            requests.remove().run();
            assertEquals(1, requests.size());
            assertTrue(connectionHandler.text().endsWith("\r\n\r\nhello"));

            requests.remove().run();
            String wire = connectionHandler.text();
            assertTrue(wire.contains("helloHTTP/1.1 200 OK"));
            assertTrue(wire.endsWith("\r\n\r\n127.0.0.1"));
            assertFalse(connectionHandler.isOpen());
            assertEquals(0, server.getPort());
        }
    }

    @Test
    public void callerCanReuseInputBeforeTheDecodeWorkerRuns() throws Exception {
        Queue<Runnable> workers = new ArrayDeque<>();
        try (HttpConnection connection = open(workers::add, Runnable::run)) {
            byte[] bytes = "POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Length: 5\r\n\r\nhello"
                    .getBytes(StandardCharsets.US_ASCII);
            ByteBuffer input = ByteBuffer.wrap(bytes);
            connection.receive(input);
            assertFalse(input.hasRemaining());
            Arrays.fill(bytes, (byte) 'x');
            connection.receive(input);
            assertEquals(1, workers.size());
            workers.remove().run();
            assertTrue(connectionHandler.text().endsWith("\r\n\r\nhello"));
            assertTrue(connectionHandler.isOpen());
        }
    }

    @Test
    public void waitsForAChunkedBodyAndItsTrailersBeforeDispatch() throws Exception {
        try (HttpConnection connection = open(Runnable::run)) {
            receive(connection, "POST /form HTTP/1.1\r\nHost: localhost\r\n"
                    + "Content-Type: application/x-www-form-urlencoded\r\nTransfer-Encoding: Chunked\r\n\r\n"
                    + "a;test=yes\r\nname=");
            assertEquals("", connectionHandler.text());

            receive(connection, "value\r\n0\r\nX-Result: ok\r\n\r");
            assertEquals("", connectionHandler.text());
            receive(connection, "\nGET /peer HTTP/1.1\r\nHost: localhost\r\n\r\n");

            assertTrue(connectionHandler.text().contains("\r\n\r\nvalueHTTP/1.1 200 OK"));
            assertTrue(connectionHandler.text().endsWith("\r\n\r\n127.0.0.1"));
            assertTrue(connectionHandler.isOpen());
        }
        assertFalse(connectionHandler.isOpen());
    }

    @Test
    public void sendsDecodeErrorsThroughTheTransportAndClosesIt() throws Exception {
        try (HttpConnection connection = open(Runnable::run)) {
            receive(connection, "POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Length: 20971521\r\n\r\n");
            assertTrue(connectionHandler.text().startsWith("HTTP/1.1 413 "));
            assertFalse(connectionHandler.isOpen());
        }
    }

    @Test
    public void bodyFramingAcceptsOptionalWhitespaceAndKeepsTheNextRequest() throws Exception {
        try (HttpConnection connection = open(Runnable::run)) {
            receive(connection, "POST /echo HTTP/1.1\r\nHost:localhost\r\nContent-Length:5\r\n\r\nhe");
            assertEquals("", connectionHandler.text());
            receive(connection, "lloPOST /form HTTP/1.1\r\nContent-Type:application/x-www-form-urlencoded\r\n"
                    + "Transfer-Encoding:\tchunked\r\n\r\na\r\nname=value\r\n0\r\n\r\n");
            assertTrue(connectionHandler.text().contains("\r\n\r\nhelloHTTP/1.1 200 OK"));
            assertTrue(connectionHandler.text().endsWith("\r\n\r\nvalue"));
        }
    }

    @Test
    public void conflictingLengthsStopDispatch() throws Exception {
        try (HttpConnection connection = open(task -> fail("Unexpected dispatch"))) {
            receive(connection, "POST /echo HTTP/1.1\r\nContent-Length: 5\r\ncontent-length: 6\r\n\r\nhello!");
            assertTrue(connectionHandler.text().startsWith("HTTP/1.1 400 "));
            assertFalse(connectionHandler.isOpen());
        }
    }

    @Test
    public void idleTimeoutClosesWithoutASecondResponse() throws Exception {
        try (HttpConnection connection = open(Runnable::run)) {
            receive(connection, "GET /peer HTTP/1.1\r\nHost: localhost\r\n\r\n");
            String reply = connectionHandler.text();
            assertTrue(reply.startsWith("HTTP/1.1 200 "));
            connection.checkTimeout(Long.MAX_VALUE);
            assertFalse(connectionHandler.isOpen());
            assertEquals(reply, connectionHandler.text());
        }
    }

    @Test
    public void queuedRequestGetsOneTimeoutResponseAndCannotRunAfterwards() throws Exception {
        Queue<Runnable> requests = new ArrayDeque<>();
        try (HttpConnection connection = open(requests::add)) {
            receive(connection, "GET /peer HTTP/1.1\r\nHost: localhost\r\n\r\n");
            connection.checkTimeout(Long.MAX_VALUE);
            String reply = connectionHandler.text();
            assertTrue(reply.startsWith("HTTP/1.1 504 "));
            assertFalse(connectionHandler.isOpen());
            requests.remove().run();
            assertEquals(reply, connectionHandler.text());
        }
    }

    @Test
    public void unfinishedBodyIsDiscardedOnTimeout() throws Exception {
        try (HttpConnection connection = open(task -> fail("Unexpected dispatch"))) {
            receive(connection, "POST /echo HTTP/1.1\r\nContent-Length: 5\r\n\r\nhe");
            assertNotNull(connection.getDecoder().getRequest());
            connection.checkTimeout(Long.MAX_VALUE);
            assertFalse(connectionHandler.isOpen());
            assertNull(connection.getDecoder().getRequest());
            assertEquals("", connectionHandler.text());
        }
    }

    @Test
    public void brokenHandlerDoesNotStopOtherConnectionsFromClosing() {
        try (HttpConnection ignored = open(Runnable::run)) {
            MemoryConnectionHandler broken = new MemoryConnectionHandler() {
                @Override
                public void close() {
                    super.close();
                    throw new IllegalStateException("test close failure");
                }
            };
            server.openConnection(broken);
            server.getCheckRequestRunnable().closeConnections();
            assertFalse(broken.isOpen());
            assertFalse(connectionHandler.isOpen());
        }
    }

    private HttpConnection open(Executor requestExecutor) {
        return open(Runnable::run, requestExecutor);
    }

    private HttpConnection open(Executor decodeExecutor, Executor requestExecutor) {
        ServerConfig config = new ServerConfig()
                .setDecodeExecutor(decodeExecutor)
                .setRequestExecutor(requestExecutor)
                .addInterceptor(MethodInterceptor.class);
        config.getRouter().addMapper("/echo", Echo.class);
        config.getRouter().addMapper("/peer", Peer.class);
        config.getRouter().addMapper("/form", Form.class);
        RequestConfig requestConfig = new RequestConfig();
        requestConfig.setMaxRequestBodySize(1024);
        requestConfig.setEnableRequestChunkedStream(true);
        server = new SimpleWebServer(config, requestConfig, null);
        return server.openConnection(connectionHandler);
    }

    private void receive(HttpConnection connection, String text) throws Exception {
        ByteBuffer input = ByteBuffer.allocateDirect(text.length() + 1);
        input.position(1);
        input.put(text.getBytes(StandardCharsets.US_ASCII));
        input.flip();
        input.position(1);
        connection.receive(input.asReadOnlyBuffer());
    }

    public static class Echo extends Controller {
        public void index() throws Exception {
            response.renderText(new String(IOUtil.getByteByInputStream(request.getInputStream()), StandardCharsets.US_ASCII));
        }
    }

    public static class Peer extends Controller {
        public void index() {
            response.renderText(request.getRemoteHost());
        }
    }

    public static class Form extends Controller {
        public void index() {
            response.renderText(request.getParaToStr("name"));
        }
    }

    private static class MemoryConnectionHandler implements ConnectionHandler {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private boolean open = true;

        @Override
        public void handleWrite(ByteBuffer bytes) {
            while (bytes.hasRemaining()) {
                output.write(bytes.get());
            }
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }

        @Override
        public InetSocketAddress getRemoteAddress() {
            return new InetSocketAddress("127.0.0.1", 12345);
        }

        private String text() {
            return new String(output.toByteArray(), StandardCharsets.US_ASCII);
        }
    }
}
