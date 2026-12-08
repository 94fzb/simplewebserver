package com.hibegin.http.server.api;

import com.hibegin.common.io.handler.ConnectionHandler;
import com.hibegin.common.io.handler.ReadWriteSelectorHandler;
import com.hibegin.common.util.ObjectUtil;
import com.hibegin.http.HttpMethod;
import com.hibegin.http.HttpVersion;
import com.hibegin.http.server.ApplicationContext;
import com.hibegin.http.server.config.RequestConfig;
import com.hibegin.http.server.config.ServerConfig;
import com.hibegin.http.server.web.cookie.Cookie;
import com.hibegin.http.server.web.session.HttpSession;

import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Map;

public interface HttpRequest {

    Map<String, String[]> getParamMap();

    Map<String, String[]> decodeParamMap();

    String getHeader(String key);

    String getRemoteHost();

    /**
     * 设置了 contextPath 的情况下 返回不包含 contextPath，及和 servlet path 类似
     * 没有设置情况，就是标准的 pathname
     * @return mapping uri
     */
    String getUri();

    String getUrl();

    String getFullUrl();

    String getRealPath();

    String getQueryStr();

    HttpMethod getMethod();

    Cookie[] getCookies();

    HttpSession getSession();

    Boolean getParaToBool(String key);

    default Boolean getParaToBool(String key, Boolean defaultValue) {
        return ObjectUtil.requireNonNullElse(getParaToBool(key), defaultValue);
    }

    String getParaToStr(String key);

    default String getParaToStr(String key, String defaultValue) {
        return ObjectUtil.requireNonNullElse(getParaToStr(key), defaultValue);
    }

    Integer getParaToInt(String key);

    default Integer getParaToInt(String key, int defaultValue) {
        return ObjectUtil.requireNonNullElse(getParaToInt(key), defaultValue);

    }

    File getFile(String key);

    /**
     * Returns the received file with multipart metadata, or {@code null} if absent.
     * Existing request implementations retain file access with unknown metadata.
     */
    default UploadedFile getUploadedFile(String key) {
        File file = getFile(key);
        return file == null ? null : new UploadedFile(key, null, null, file);
    }

    Map<String, Object> getAttr();

    String getScheme();

    Map<String, String> getHeaderMap();

    InputStream getInputStream();

    RequestConfig getRequestConfig();

    ReadWriteSelectorHandler getHandler();

    /** Returns the connection handler, including for requests received without a selector. */
    default ConnectionHandler getConnectionHandler() {
        return getHandler();
    }

    long getCreateTime();

    ByteBuffer getInputByteBuffer();

    ByteBuffer getRequestBodyByteBuffer();

    ByteBuffer getRequestBodyByteBuffer(int offset);

    ServerConfig getServerConfig();

    ApplicationContext getApplicationContext();

    HttpVersion getHttpVersion();

    String getContextPath();
}
