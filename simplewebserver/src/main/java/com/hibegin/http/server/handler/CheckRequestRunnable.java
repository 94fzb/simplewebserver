package com.hibegin.http.server.handler;

import com.hibegin.http.server.api.HttpRequestDeCoder;
import com.hibegin.http.server.config.ServerConfig;

import java.nio.channels.SocketChannel;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class CheckRequestRunnable implements Runnable {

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
        connections.forEach(connection -> connection.checkTimeout(serverConfig.getTimeout()));
    }

    public void closeConnections() {
        stopped = true;
        connections.forEach(HttpConnection::close);
    }

    /** The current requests on NIO connections. */
    public Map<SocketChannel, HttpRequestHandlerRunnable> getChannelHttpRequestHandlerThreadMap() {
        return channelHttpRequestHandlerThreadMap;
    }
}
