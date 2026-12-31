package com.hibegin.http.server.handler;

import com.hibegin.common.io.handler.ConnectionHandler;
import com.hibegin.common.io.handler.ReadWriteSelectorHandler;
import com.hibegin.http.HttpMethod;
import com.hibegin.http.server.ApplicationContext;
import com.hibegin.http.server.ReadWriteSelectorHandlerBuilder;
import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.config.RequestConfig;
import com.hibegin.http.server.config.ResponseConfig;
import com.hibegin.http.server.execption.PlainRequestToSslPortException;
import com.hibegin.http.server.impl.SimpleHttpResponse;
import com.hibegin.http.server.util.HttpRequestBuilder;

import java.io.IOException;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;

public class HttpRequestMessageHandler {

    private final Map<SocketChannel, HttpConnection> connections = new ConcurrentHashMap<>();
    private final ApplicationContext applicationContext;
    private final ReadWriteSelectorHandlerBuilder builder;
    private final RequestConfig requestConfig;
    private final ResponseConfig responseConfig;

    public HttpRequestMessageHandler(ApplicationContext applicationContext, ReadWriteSelectorHandlerBuilder builder,
                                     RequestConfig requestConfig, ResponseConfig responseConfig) {
        this.applicationContext = applicationContext;
        this.builder = builder;
        this.requestConfig = requestConfig;
        this.responseConfig = responseConfig;
    }

    public HttpConnection openConnection(ConnectionHandler connectionHandler) {
        HttpConnection connection = new HttpConnection(applicationContext, requestConfig, responseConfig, connectionHandler, () -> {});
        applicationContext.getCheckRequestRunnable().track(connection, null);
        return connection;
    }

    private HttpConnection getConnection(SocketChannel channel) throws IOException {
        synchronized (channel) {
            HttpConnection connection = connections.get(channel);
            if (connection == null) {
                ReadWriteSelectorHandler handler = builder.getReadWriteSelectorHandlerInstance(channel);
                connection = new HttpConnection(applicationContext, requestConfig, responseConfig, handler,
                        () -> connections.remove(channel));
                connections.put(channel, connection);
                applicationContext.getCheckRequestRunnable().track(connection, channel);
            }
            return connection;
        }
    }

    public void addBytesToQueue(SelectionKey key, SocketChannel socket, byte[] bytes, boolean toFirst) throws Exception {
        if (bytes != null && bytes.length > 0 && socket.isOpen()) {
            receive(getConnection(socket), bytes, toFirst);
        }
    }

    private void receive(HttpConnection connection, byte[] bytes, boolean toFirst) throws IOException {
        try {
            connection.receiveOwned(bytes, toFirst);
        } catch (RejectedExecutionException e) {
            stopInput(connection);
        } catch (IOException e) {
            stopInput(connection);
            throw e;
        }
    }

    // Never run request destruction on the selector. Closing the transport stops
    // further input and lets the checker or a worker reap the connection.
    private void stopInput(HttpConnection connection) {
        ConnectionHandler handler = connection.getConnectionHandler();
        if (handler.isOpen()) {
            handler.close();
        }
    }

    public void doRead(SocketChannel channel, SelectionKey key) throws Exception {
        if (channel == null || !channel.isOpen()) {
            return;
        }
        HttpConnection connection = getConnection(channel);
        byte[] bytes;
        try {
            ReadWriteSelectorHandler handler = (ReadWriteSelectorHandler) connection.getConnectionHandler();
            bytes = handler.handleRead().array();
        } catch (PlainRequestToSslPortException e) {
            HttpRequest request = HttpRequestBuilder.buildRequest(HttpMethod.GET, "/", "127.0.0.1", "", requestConfig, applicationContext);
            HttpExceptionUtils.handleException(applicationContext.getServerConfig(),
                    new HttpRequestHandlerRunnable(request, new SimpleHttpResponse(request, responseConfig)), 400, e);
            return;
        } catch (IOException e) {
            stopInput(connection);
            throw e;
        }
        receive(connection, bytes, false);
    }

    /** @deprecated Retained for callers of the 4.2.0 map demonstration. */
    @Deprecated
    public static void main(String[] args) {
        Map<String, String> m = new HashMap<>();
        String a = m.computeIfAbsent("a", k -> "2");
        System.out.println("m = " + m);
        System.out.println("a = " + a);
    }
}
