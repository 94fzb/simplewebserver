package com.hibegin.http.server.handler;

import com.hibegin.common.io.handler.ConnectionHandler;
import com.hibegin.common.HybridStorage;
import com.hibegin.common.util.LoggerUtil;
import com.hibegin.http.HttpMethod;
import com.hibegin.http.server.ApplicationContext;
import com.hibegin.http.server.config.RequestConfig;
import com.hibegin.http.server.config.ResponseConfig;
import com.hibegin.http.server.config.ServerConfig;
import com.hibegin.http.server.execption.HttpCodeException;
import com.hibegin.http.server.impl.HttpRequestDecoderImpl;
import com.hibegin.http.server.impl.SimpleHttpRequest;
import com.hibegin.http.server.impl.SimpleHttpResponse;
import com.hibegin.http.server.util.FileCacheKit;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Receives raw HTTP bytes and owns the request state for one connection. */
public final class HttpConnection implements AutoCloseable {

    private static final Logger LOGGER = LoggerUtil.getLogger(HttpConnection.class);
    private static final AtomicLong FILE_ID = new AtomicLong();

    private final ConnectionHandler connectionHandler;
    private final HttpRequestDecoderImpl decoder;
    private final RequestConfig requestConfig;
    private final ResponseConfig responseConfig;
    private final ServerConfig serverConfig;
    private final HybridStorage storage;
    private final CheckRequestRunnable checker;
    private final Runnable onClose;
    private final Deque<String> pending = new ArrayDeque<>();

    private long pendingBytes;
    private boolean draining;
    // While true the drain worker exclusively owns decoder, including cleanup on close.
    private boolean decoding;
    private boolean requestRunning;
    private boolean closed;
    private HttpRequestHandlerRunnable activeRequest;

    HttpConnection(ApplicationContext context, RequestConfig requestConfig, ResponseConfig responseConfig,
                   ConnectionHandler connectionHandler, Runnable onClose) {
        this.connectionHandler = Objects.requireNonNull(connectionHandler);
        this.decoder = new HttpRequestDecoderImpl(requestConfig, context, connectionHandler);
        this.requestConfig = requestConfig;
        this.responseConfig = responseConfig;
        this.serverConfig = context.getServerConfig();
        this.storage = serverConfig.getHybridStorage();
        this.checker = context.getCheckRequestRunnable();
        this.onClose = onClose;
    }

    HttpRequestDecoderImpl getDecoder() {
        return decoder;
    }

    ConnectionHandler getConnectionHandler() {
        return connectionHandler;
    }

    /** Accepts the remaining bytes in a read-ready buffer. The caller may reuse the buffer on return. */
    public void receive(ByteBuffer bytes) throws IOException {
        byte[] input = new byte[bytes.remaining()];
        bytes.get(input);
        receiveOwned(input, false);
    }

    void receiveOwned(byte[] bytes, boolean toFirst) throws IOException {
        if (bytes.length == 0) {
            return;
        }
        try {
            synchronized (this) {
                if (closed || !connectionHandler.isOpen()) {
                    throw new IOException("HTTP connection is closed");
                }
                enqueue(bytes, toFirst);
            }
            scheduleDecode();
        } catch (Exception e) {
            close();
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException("Could not queue HTTP bytes", e);
        }
    }

    private void enqueue(byte[] bytes, boolean toFirst) throws Exception {
        String name = FileCacheKit.SERVER_WEB_SERVER_TEMP_FILE_PREFIX + "req-event-" + System.currentTimeMillis()
                + "-" + FILE_ID.incrementAndGet() + FileCacheKit.suffix(String.valueOf(serverConfig.getPort()));
        RequestEventStorable event = new RequestEventStorable(bytes, name);
        String key = pendingBytes + bytes.length > requestConfig.getRequestMaxBufferSize()
                ? storage.putToDisk(event) : storage.put(event);
        pendingBytes += bytes.length;
        if (toFirst) {
            pending.addFirst(key);
        } else {
            pending.addLast(key);
        }
    }

    private void scheduleDecode() {
        synchronized (this) {
            if (closed || draining || requestRunning || pending.isEmpty()) {
                return;
            }
            draining = true;
        }
        try {
            serverConfig.getDecodeExecutor().execute(this::drain);
        } catch (RejectedExecutionException e) {
            close();
        }
    }

    private void drain() {
        try {
            while (true) {
                String event;
                synchronized (this) {
                    if (closed || !connectionHandler.isOpen()) {
                        break;
                    }
                    if (requestRunning || pending.isEmpty()) {
                        draining = false;
                        return;
                    }
                    event = pending.removeFirst();
                    pendingBytes -= storage.getLengthByKey(event);
                }
                RequestEvent input = storage.getAndRemove(event);
                decode(input.getRequestBody());
            }
        } catch (HttpCodeException e) {
            fail(e.getCode(), e);
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Could not process HTTP bytes", e);
            fail(500, e);
        } catch (Error e) {
            close();
            throw e;
        } finally {
            // The worker relinquishes ownership inside the lock when the queue needs to wait.
            if (!connectionHandler.isOpen()) {
                close();
            }
        }
    }

    private synchronized void enqueueRemaining(byte[] bytes) throws Exception {
        if (!closed) {
            enqueue(bytes, true);
        }
    }

    private void finishDecode(HttpRequestHandlerRunnable previous) {
        SimpleHttpRequest partial;
        synchronized (this) {
            decoding = false;
            if (!closed) {
                return;
            }
            partial = resetDecoder();
        }
        if (previous != null && previous.getRequest() == partial) {
            // close() already took responsibility for notifying this tunnel's listeners.
            partial.deleteTempUploadFiles();
        } else {
            discardPartial(partial);
        }
    }

    private void decode(byte[] bytes) throws Exception {
        HttpRequestHandlerRunnable previous;
        synchronized (this) {
            if (closed || !connectionHandler.isOpen()) {
                return;
            }
            previous = activeRequest;
            decoding = true;
        }
        try {
            // draining serializes input. The selector must still be able to enqueue
            // data or close the connection while a body listener waits on I/O.
            if (!ParseHttpMessageRunnable.decode(decoder, bytes, this::enqueueRemaining)) {
                return;
            }
            if (serverConfig.isSupportHttp2()) {
                ParseHttpMessageRunnable.renderUpgradeHttp2Response(new SimpleHttpResponse(decoder.getRequest(), responseConfig));
                return;
            }
        } finally {
            finishDecode(previous);
        }

        HttpRequestHandlerRunnable request;
        synchronized (this) {
            if (closed || !connectionHandler.isOpen()) {
                return;
            }
            SimpleHttpRequest decoded = (SimpleHttpRequest) decoder.getRequest();
            if (decoded.getMethod() == HttpMethod.CONNECT && activeRequest != null
                    && activeRequest.getRequest() == decoded) {
                return;
            }
            if (decoded.getMethod() != HttpMethod.CONNECT) {
                decoder.doNext();
                requestRunning = true;
            }
            request = new HttpRequestHandlerRunnable(decoded, new SimpleHttpResponse(decoded, responseConfig)) {
                @Override
                public void run() {
                    try {
                        if (isOpen()) {
                            super.run();
                        }
                    } finally {
                        requestFinished(this);
                    }
                }
            };
            activeRequest = request;
            checker.trackRequest(this, request);
        }
        try {
            if (previous != null) {
                previous.close();
            }
            serverConfig.getRequestExecutor().execute(request);
        } catch (RejectedExecutionException e) {
            request.getResponse().addHeader("Connection", "close");
            HttpExceptionUtils.handleException(serverConfig, request, 503, e);
            close();
        }
    }

    private void requestFinished(HttpRequestHandlerRunnable request) {
        if (!connectionHandler.isOpen()) {
            close();
            return;
        }
        synchronized (this) {
            if (request != activeRequest) {
                return;
            }
            requestRunning = false;
        }
        scheduleDecode();
    }

    private void fail(int status, Exception e) {
        try {
            SimpleHttpRequest request;
            synchronized (this) {
                request = (SimpleHttpRequest) decoder.getRequest();
            }
            if (request != null) {
                SimpleHttpResponse response = new SimpleHttpResponse(request, responseConfig);
                response.addHeader("Connection", "close");
                HttpExceptionUtils.handleException(serverConfig, new HttpRequestHandlerRunnable(request, response), status, e);
            }
        } finally {
            close();
        }
    }

    void checkTimeout(int timeout) {
        if (!connectionHandler.isOpen()) {
            close();
            return;
        }
        HttpRequestHandlerRunnable request;
        synchronized (this) {
            request = activeRequest;
        }
        if (request != null && timeout > 0
                && System.currentTimeMillis() - request.getRequest().getCreateTime() > timeout * 1000L) {
            request.getResponse().renderCode(504);
            close();
        }
    }

    private SimpleHttpRequest resetDecoder() {
        SimpleHttpRequest partial = (SimpleHttpRequest) decoder.getRequest();
        decoder.doNext();
        return partial;
    }

    private void discardPartial(SimpleHttpRequest partial) {
        if (partial == null) {
            return;
        }
        if (partial.getMethod() == HttpMethod.CONNECT && serverConfig.getHttpRequestDecodeListener() != null) {
            // A coalesced CONNECT header and body can open an upstream socket
            // in the body callback before the first request is dispatched.
            new HttpRequestHandlerRunnable(partial, new SimpleHttpResponse(partial, responseConfig)).close();
        } else {
            partial.deleteTempUploadFiles();
        }
    }

    @Override
    public void close() {
        HttpRequestHandlerRunnable request;
        boolean deferFileCleanup;
        SimpleHttpRequest partial;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            request = activeRequest;
            activeRequest = null;
            // Let an in-flight decode clean up its own partial request. Still
            // destroy the active tunnel now to unblock its upstream writer.
            deferFileCleanup = decoding && request != null
                    && request.getRequest().getMethod() == HttpMethod.CONNECT;
            partial = decoding ? null : resetDecoder();
            pending.forEach(storage::remove);
            pending.clear();
            pendingBytes = 0;
        }
        try {
            if (connectionHandler.isOpen()) {
                connectionHandler.close();
            }
        } finally {
            checker.remove(this);
            onClose.run();
            if (partial != null && (request == null || partial != request.getRequest())) {
                discardPartial(partial);
            }
            if (request != null) {
                request.close(deferFileCleanup);
            }
        }
    }
}
