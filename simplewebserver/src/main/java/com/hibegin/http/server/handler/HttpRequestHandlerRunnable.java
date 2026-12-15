package com.hibegin.http.server.handler;

import com.hibegin.common.io.handler.ConnectionHandler;
import com.hibegin.common.util.LoggerUtil;
import com.hibegin.http.HttpMethod;
import com.hibegin.http.server.api.*;
import com.hibegin.http.server.execption.HttpCodeException;
import com.hibegin.http.server.impl.SimpleHttpRequest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

public class HttpRequestHandlerRunnable implements Runnable {

    private static final Logger LOGGER = LoggerUtil.getLogger(HttpRequestHandlerRunnable.class);

    private final HttpRequest request;

    private final HttpResponse response;
    private final AtomicBoolean closed = new AtomicBoolean();

    public HttpRequestHandlerRunnable(HttpRequest request, HttpResponse response) {
        this.request = request;
        this.response = response;
    }

    protected boolean isOpen() {
        ConnectionHandler connectionHandler = request.getHandler();
        if (connectionHandler == null) {
            connectionHandler = request.getConnectionHandler();
        }
        return connectionHandler != null && connectionHandler.isOpen();
    }

    @Override
    public void run() {
        try {
            for (HttpRequestListener httpRequestListener : request.getServerConfig().getHttpRequestListenerList()) {
                httpRequestListener.onCreate(request, response);
            }
            for (Interceptor interceptor : request.getApplicationContext().getInterceptors()) {
                if (interceptor instanceof HandleAbleInterceptor) {
                    if (!((HandleAbleInterceptor) interceptor).isHandleAble(request)) {
                        continue;
                    }
                }
                if (!interceptor.doInterceptor(request, response)) {
                    break;
                }
            }
        } catch (Throwable e) {
            int errorCode = e instanceof HttpCodeException ? ((HttpCodeException) e).getCode() : 500;
            HttpErrorHandle errorHandle = request.getServerConfig().getErrorHandle(errorCode);
            if (Objects.nonNull(errorHandle)) {
                if (e instanceof InvocationTargetException) {
                    errorHandle.doHandle(request, response, ((InvocationTargetException) e).getTargetException());
                } else {
                    errorHandle.doHandle(request, response, e);
                }
                return;
            }
            defaultErrorResponse(e);
        } finally {
            request.getServerConfig().getHttpRequestListenerList().forEach(httpRequestListener -> {
                httpRequestListener.onHandled(request, response);
            });
            if (request.getMethod() == HttpMethod.CONNECT) {
                //ignore
            } else {
                String responseConnection = response.getHeader().get("Connection");
                boolean needClose = "close".equalsIgnoreCase(responseConnection);
                if (needClose) {
                    // 渲染错误页面
                    if (isOpen()) {
                        LOGGER.log(Level.WARNING, request.getUri() + " forget close stream");
                        response.renderCode(404);
                    }
                    close();
                } else {
                    if (request instanceof SimpleHttpRequest) {
                        ((SimpleHttpRequest) request).deleteTempUploadFiles();
                    }
                }
            }
            //System.out.println("(System.nanoTime() - start) = " + (System.nanoTime() - request.getCreateTime()));
        }
    }

    private void defaultErrorResponse(Throwable e) {
        ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
        try {
            byteArrayOutputStream.write(LoggerUtil.recordStackTraceMsg(e).getBytes());
        } catch (IOException e1) {
            //e1.printStackTrace();
        }
        LOGGER.log(Level.SEVERE, "dispose error ", e);
        response.write(byteArrayOutputStream, 500);
    }

    public HttpRequest getRequest() {
        return request;
    }

    public HttpResponse getResponse() {
        return response;
    }

    public void close() {
        close(false);
    }

    void close(boolean deferFileCleanup) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (!deferFileCleanup && request instanceof SimpleHttpRequest) {
            ((SimpleHttpRequest) request).deleteTempUploadFiles();
        }
        for (HttpRequestListener requestListener : request.getApplicationContext().getServerConfig().getHttpRequestListenerList()) {
            try {
                requestListener.onDestroy(getRequest(), getResponse());
            } catch (RuntimeException e) {
                // One listener must not skip later cleanup or cancel the periodic checker.
                LOGGER.log(Level.WARNING, "Request destroy listener failed", e);
            }
        }
    }
}
