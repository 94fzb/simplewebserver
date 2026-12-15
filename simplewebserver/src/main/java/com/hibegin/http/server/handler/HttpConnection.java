package com.hibegin.http.server.handler;

import com.hibegin.common.HybridStorage;
import com.hibegin.common.io.handler.ConnectionHandler;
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

    // Only queue publication, worker ownership and request handoff use the connection monitor.
    // DECODING means the worker also owns partial-request cleanup if the connection closes.
    private enum State { IDLE, DRAINING, DECODING, CLOSED }

    private static final class PendingInput {
        final int length;
        String key;

        PendingInput(int length) {
            this.length = length;
        }
    }

    private final Deque<PendingInput> pending = new ArrayDeque<>();
    private long pendingBytes;
    private State state = State.IDLE;
    private boolean requestRunning;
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
        try {
            receiveOwned(input, false);
        } catch (RejectedExecutionException e) {
            close();
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    void receiveOwned(byte[] bytes, boolean toFirst) throws IOException {
        if (bytes.length == 0) {
            return;
        }
        try {
            if (!connectionHandler.isOpen() || !enqueue(bytes, toFirst)) {
                throw new IOException("HTTP connection is closed");
            }
        } catch (RejectedExecutionException | IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Could not queue HTTP bytes", e);
        }
    }

    private boolean enqueue(byte[] bytes, boolean toFirst) throws Exception {
        // Reserve the position before touching storage. A slower write must not
        // let a later fragment overtake it, or hold up a concurrent close.
        PendingInput input = new PendingInput(bytes.length);
        boolean spill;
        synchronized (this) {
            if (state == State.CLOSED) {
                return false;
            }
            pendingBytes += input.length;
            spill = pendingBytes > requestConfig.getRequestMaxBufferSize();
            if (toFirst) {
                pending.addFirst(input);
            } else {
                pending.addLast(input);
            }
        }
        String name = FileCacheKit.SERVER_WEB_SERVER_TEMP_FILE_PREFIX + "req-event-" + System.currentTimeMillis()
                + "-" + FILE_ID.incrementAndGet() + FileCacheKit.suffix(String.valueOf(serverConfig.getPort()));
        RequestEventStorable event = new RequestEventStorable(bytes, name);
        String key = spill ? storage.putToDisk(event) : storage.put(event);
        boolean accepted;
        boolean submit;
        synchronized (this) {
            accepted = state != State.CLOSED;
            if (accepted) {
                input.key = key;
            }
            submit = claimDrain();
        }
        if (!accepted) {
            storage.remove(key);
        } else if (submit) {
            serverConfig.getDecodeExecutor().execute(this::drain);
        }
        return accepted;
    }

    private boolean hasReadyInput() {
        return !requestRunning && !pending.isEmpty() && pending.getFirst().key != null;
    }

    // Called under the connection monitor. Submit outside it, even for inline executors.
    private boolean claimDrain() {
        if (state != State.IDLE || !hasReadyInput()) {
            return false;
        }
        state = State.DRAINING;
        return true;
    }

    private void drain() {
        try {
            while (true) {
                PendingInput event;
                synchronized (this) {
                    if (state == State.CLOSED || !connectionHandler.isOpen()) {
                        break;
                    }
                    if (!hasReadyInput()) {
                        state = State.IDLE;
                        return;
                    }
                    event = pending.removeFirst();
                    pendingBytes -= event.length;
                }
                RequestEvent input = storage.getAndRemove(event.key);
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

    private void finishDecode(HttpRequestHandlerRunnable previous) {
        SimpleHttpRequest partial;
        synchronized (this) {
            if (state != State.CLOSED) {
                state = State.DRAINING;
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
            if (state == State.CLOSED || !connectionHandler.isOpen()) {
                return;
            }
            previous = activeRequest;
            state = State.DECODING;
        }
        try {
            // The worker owns the decoder. Keep the queue accessible to the
            // selector and checker while a body listener waits on I/O.
            if (!ParseHttpMessageRunnable.decode(decoder, bytes, remaining -> enqueue(remaining, true))) {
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
            if (state == State.CLOSED || !connectionHandler.isOpen()) {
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
            if (!claimDrain()) {
                return;
            }
        }
        try {
            serverConfig.getDecodeExecutor().execute(this::drain);
        } catch (RejectedExecutionException e) {
            close();
        }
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
            if (state == State.CLOSED) {
                return;
            }
            boolean decoding = state == State.DECODING;
            state = State.CLOSED;
            request = activeRequest;
            activeRequest = null;
            // Let an in-flight decode clean up its own partial request. Still
            // destroy the active tunnel now to unblock its upstream writer.
            deferFileCleanup = decoding && request != null
                    && request.getRequest().getMethod() == HttpMethod.CONNECT;
            partial = decoding ? null : resetDecoder();
        }
        try {
            if (connectionHandler.isOpen()) {
                connectionHandler.close();
            }
        } finally {
            checker.remove(this);
            onClose.run();
            // CLOSED gives this thread exclusive ownership of published keys.
            // An unfinished enqueue will discard its own key on publication.
            for (PendingInput input : pending) {
                if (input.key != null) {
                    storage.remove(input.key);
                }
            }
            pending.clear();
            if (partial != null && (request == null || partial != request.getRequest())) {
                discardPartial(partial);
            }
            if (request != null) {
                request.close(deferFileCleanup);
            }
        }
    }
}
