package com.hibegin.http.server.handler;

import com.hibegin.http.HttpMethod;
import com.hibegin.http.server.ApplicationContext;
import com.hibegin.http.server.ReadWriteSelectorHandlerBuilder;
import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.api.HttpRequestDeCoder;
import com.hibegin.http.server.config.RequestConfig;
import com.hibegin.http.server.config.ResponseConfig;
import com.hibegin.http.server.config.ServerConfig;
import com.hibegin.http.server.execption.PlainRequestToSslPortException;
import com.hibegin.http.server.impl.HttpRequestDecoderImpl;
import com.hibegin.http.server.impl.SimpleHttpRequest;
import com.hibegin.http.server.impl.SimpleHttpResponse;
import com.hibegin.http.server.util.FileCacheKit;
import com.hibegin.http.server.util.HttpRequestBuilder;

import java.io.IOException;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

public class HttpRequestMessageHandler {

    private final ApplicationContext applicationContext;
    // An entry exists while one worker owns this channel. Its deque is guarded by the channel.
    private final Map<SocketChannel, Deque<String>> pendingEvents = new ConcurrentHashMap<>();
    private final ReadWriteSelectorHandlerBuilder readWriteSelectorHandlerBuilder;
    private final RequestConfig requestConfig;
    private final ResponseConfig responseConfig;
    private final ServerConfig serverConfig;
    private static final AtomicLong FILE_ID = new AtomicLong();

    public HttpRequestMessageHandler(ApplicationContext applicationContext, ReadWriteSelectorHandlerBuilder readWriteSelectorHandlerBuilder,
                                     RequestConfig requestConfig, ResponseConfig responseConfig) {
        this.applicationContext = applicationContext;
        this.readWriteSelectorHandlerBuilder = readWriteSelectorHandlerBuilder;
        this.requestConfig = requestConfig;
        this.responseConfig = responseConfig;
        this.serverConfig = applicationContext.getServerConfig();
    }

    private void drain(SocketChannel socket, Deque<String> events) {
        try {
            while (true) {
                String eventKey;
                synchronized (socket) {
                    if (!socket.isOpen()) {
                        break;
                    }
                    eventKey = events.pollFirst();
                    if (eventKey == null) {
                        pendingEvents.remove(socket);
                        return;
                    }
                }
                new ParseHttpMessageRunnable(eventKey, applicationContext, responseConfig, socket) {
                    @Override
                    public void addBytesToQueue(SelectionKey key, SocketChannel channel, byte[] bytes, boolean toFirst) throws Exception {
                        HttpRequestMessageHandler.this.addBytesToQueue(key, channel, bytes, toFirst);
                    }
                }.run();
            }
        } catch (RuntimeException | Error e) {
            closeAndDiscard(socket, events);
            throw e;
        }
        closeAndDiscard(socket, events);
    }

    private void closeAndDiscard(SocketChannel socket, Deque<String> events) {
        HttpRequestDeCoder decoder = applicationContext.getHttpDeCoderMap().get(socket);
        try {
            if (decoder == null) {
                socket.close();
            } else {
                decoder.getHandler().close();
                HttpRequest partial = decoder.getRequest();
                if (partial instanceof SimpleHttpRequest) {
                    ((SimpleHttpRequest) partial).deleteTempUploadFiles();
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to close connection", e);
        } finally {
            synchronized (socket) {
                pendingEvents.remove(socket);
                events.forEach(serverConfig.getHybridStorage()::remove);
                events.clear();
            }
        }
    }

    public static void main(String[] args) {
        Map<String, String> m = new HashMap<>();
        String a = m.computeIfAbsent("a", (k) -> "2");
        System.out.println("m = " + m);
        System.out.println("a = " + a);
    }

    private static String generatorFileName(long port) {
        return FileCacheKit.SERVER_WEB_SERVER_TEMP_FILE_PREFIX + "req-event-" + System.currentTimeMillis() + "-" + FILE_ID.incrementAndGet() + FileCacheKit.suffix(port + "");
    }

    public void addBytesToQueue(SelectionKey key, SocketChannel socket, byte[] bytes, boolean toFirst) throws Exception {
        if (Objects.isNull(bytes) || bytes.length == 0) {
            return;
        }
        Deque<String> events;
        synchronized (socket) {
            if (!socket.isOpen()) {
                return;
            }
            Deque<String> pending = pendingEvents.get(socket);
            long buffered = pending == null ? 0 : pending.stream().mapToLong(serverConfig.getHybridStorage()::getLengthByKey).sum();
            RequestEventStorable event = new RequestEventStorable(key, bytes, generatorFileName(serverConfig.getPort()));
            String eventKey = buffered + bytes.length > requestConfig.getRequestMaxBufferSize()
                    ? serverConfig.getHybridStorage().putToDisk(event) : serverConfig.getHybridStorage().put(event);
            if (pending != null) {
                if (toFirst) {
                    pending.addFirst(eventKey);
                } else {
                    pending.addLast(eventKey);
                }
                return;
            }
            events = new ArrayDeque<>();
            events.add(eventKey);
            pendingEvents.put(socket, events);
        }
        try {
            serverConfig.getDecodeExecutor().execute(() -> drain(socket, events));
        } catch (RejectedExecutionException e) {
            // No request has been decoded yet. Release its stored bytes and let the peer reconnect.
            closeAndDiscard(socket, events);
        }
    }

    public void doRead(SocketChannel channel, SelectionKey key) throws Exception {
        if (Objects.isNull(channel) || !channel.isOpen()) {
            return;
        }
        try {
            HttpRequestDeCoder codecEntry = applicationContext.getHttpDeCoderMap().get(channel);
            if (Objects.isNull(codecEntry)) {
                codecEntry = new HttpRequestDecoderImpl(requestConfig, applicationContext, readWriteSelectorHandlerBuilder.getReadWriteSelectorHandlerInstance(channel));
                applicationContext.getHttpDeCoderMap().put(channel, codecEntry);
            }
            byte[] data = codecEntry.getHandler().handleRead().array();
            if (data.length == 0) {
                return;
            }
            addBytesToQueue(key, channel, data, false);
        } catch (PlainRequestToSslPortException e) {
            HttpRequest httpRequest = HttpRequestBuilder.buildRequest(HttpMethod.GET, "/", "127.0.0.1", "", requestConfig, applicationContext);
            HttpExceptionUtils.handleException(serverConfig, new HttpRequestHandlerRunnable(httpRequest, new SimpleHttpResponse(httpRequest, responseConfig)), 400, e);
        }
    }

}
