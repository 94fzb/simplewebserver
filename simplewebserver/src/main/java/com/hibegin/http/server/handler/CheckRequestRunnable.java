package com.hibegin.http.server.handler;

import com.hibegin.common.util.LoggerUtil;
import com.hibegin.http.server.api.HttpRequestDeCoder;
import com.hibegin.http.server.config.ServerConfig;

import java.nio.channels.SocketChannel;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

public class CheckRequestRunnable implements Runnable {

    private static final Logger LOGGER = LoggerUtil.getLogger(CheckRequestRunnable.class);
    private final Set<HttpConnection> connections = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Map<HttpConnection, SocketChannel> channels = new ConcurrentHashMap<>();
    private final Map<SocketChannel, HttpRequestHandlerRunnable> channelHttpRequestHandlerThreadMap = new ConcurrentHashMap<>();
    private final Map<SocketChannel, HttpRequestDeCoder> httpDeCoderMap;
    private final ServerConfig serverConfig;
    private volatile boolean stopped;

    public CheckRequestRunnable(ServerConfig serverConfig, Map<SocketChannel, HttpRequestDeCoder> httpDeCoderMap) {
        this.serverConfig = serverConfig;
        this.httpDeCoderMap = httpDeCoderMap;
    }

    void track(HttpConnection connection, SocketChannel channel) {
        if (channel != null) {
            channels.put(connection, channel);
            httpDeCoderMap.put(channel, connection.getDecoder());
        }
        connections.add(connection);
        if (stopped) {
            connection.close();
        }
    }

    void trackRequest(HttpConnection connection, HttpRequestHandlerRunnable request) {
        SocketChannel channel = channels.get(connection);
        if (channel != null) {
            channelHttpRequestHandlerThreadMap.put(channel, request);
        }
    }

    void remove(HttpConnection connection) {
        connections.remove(connection);
        SocketChannel channel = channels.remove(connection);
        if (channel != null) {
            httpDeCoderMap.remove(channel);
            channelHttpRequestHandlerThreadMap.remove(channel);
        }
    }

    @Override
    public void run() {
        int timeout = serverConfig.getTimeout();
        long expiresBefore = timeout > 0 ? System.currentTimeMillis() - timeout * 1000L : 0;
        for (HttpConnection connection : connections) {
            try {
                connection.checkTimeout(expiresBefore);
            } catch (RuntimeException e) {
                // A failed handler must not cancel future scheduled checks.
                LOGGER.log(Level.WARNING, "HTTP connection check failed", e);
                closeConnection(connection);
            }
        }
    }

    public void closeConnections() {
        stopped = true;
        connections.forEach(this::closeConnection);
    }

    private void closeConnection(HttpConnection connection) {
        try {
            connection.close();
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "HTTP connection close failed", e);
        }
    }

    /** The current requests on NIO connections. */
    public Map<SocketChannel, HttpRequestHandlerRunnable> getChannelHttpRequestHandlerThreadMap() {
        return channelHttpRequestHandlerThreadMap;
    }
}
