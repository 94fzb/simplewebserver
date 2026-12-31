package com.hibegin.http.server.impl;

import com.hibegin.common.io.handler.ConnectionHandler;
import com.hibegin.common.BaseLockObject;
import com.hibegin.common.io.handler.ReadWriteSelectorHandler;
import com.hibegin.common.util.EnvKit;
import com.hibegin.common.util.IOUtil;
import com.hibegin.common.util.LoggerUtil;
import com.hibegin.common.util.ObjectUtil;
import com.hibegin.http.HttpMethod;
import com.hibegin.http.HttpVersion;
import com.hibegin.http.io.ChunkedStreamUtils;
import com.hibegin.http.server.ApplicationContext;
import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.api.UploadedFile;
import com.hibegin.http.server.config.RequestConfig;
import com.hibegin.http.server.config.ServerConfig;
import com.hibegin.http.server.util.FileCacheKit;
import com.hibegin.http.server.util.HttpQueryStringUtils;
import com.hibegin.http.server.util.PathUtil;
import com.hibegin.http.server.web.cookie.Cookie;
import com.hibegin.http.server.web.session.HttpSession;
import com.hibegin.http.server.web.session.SessionUtil;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.util.*;
import java.util.logging.Level;
import java.util.logging.Logger;

public class SimpleHttpRequest extends BaseLockObject implements HttpRequest {

    private static final Logger LOGGER = LoggerUtil.getLogger(SimpleHttpRequest.class);
    private final RequestConfig requestConfig;
    private final ApplicationContext applicationContext;
    private final ConnectionHandler connectionHandler;
    protected long createTime;
    protected Map<String, String> header = new LinkedHashMap<>();
    protected Map<String, String[]> paramMap;
    protected String uri;
    protected String queryStr;
    protected HttpMethod method;
    protected Map<String, File> files;
    private Map<String, UploadedFile> uploadedFiles;
    protected File tmpRequestBodyFile;
    protected String requestHeaderStr;
    private String versionHeader;
    private HttpVersion httpVersion = HttpVersion.HTTP_1_0;
    protected InputStream inputStream;
    private Cookie[] cookies;
    private HttpSession session;
    private Map<String, Object> attr;
    protected String contextPath;


    protected SimpleHttpRequest(ReadWriteSelectorHandler handler, ApplicationContext applicationContext, RequestConfig requestConfig) {
        this((ConnectionHandler) handler, applicationContext, requestConfig);
    }

    protected SimpleHttpRequest(ConnectionHandler connectionHandler, ApplicationContext applicationContext, RequestConfig requestConfig) {
        this.requestConfig = requestConfig;
        this.createTime = System.currentTimeMillis();
        this.connectionHandler = connectionHandler;
        this.applicationContext = applicationContext;
        this.contextPath = applicationContext.getServerConfig().getContextPath();
    }

    @Override
    public Map<String, String[]> getParamMap() {
        return paramMap;
    }

    @Override
    public String getHeader(String key) {
        Map<String, String> map = getHeaderMap();
        String headerValue = map.get(key);
        if (headerValue != null) {
            return headerValue;
        }
        for (Map.Entry<String, String> entry : map.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    @Override
    public String getRemoteHost() {
        InetSocketAddress address = connectionHandler == null ? null : connectionHandler.getRemoteAddress();
        return address == null ? null : address.getHostString();
    }

    @Override
    public HttpMethod getMethod() {
        return method;
    }

    @Override
    public String getUrl() {
        return getScheme() + "://" + getHeader("Host") + getContextPath() + getUri();
    }

    @Override
    public String getRealPath() {
        return PathUtil.getStaticPath();
    }

    @Override
    public Cookie[] getCookies() {
        if (cookies == null) {
            dealWithCookie(false);
        }
        if (cookies == null) {
            //avoid not happen NullPointException
            cookies = new Cookie[0];
        }
        return cookies;
    }

    @Override
    public HttpSession getSession() {
        if (session == null) {
            dealWithCookie(true);
        }
        return session;
    }

    private void dealWithCookie(boolean create) {
        String cookieStr = ObjectUtil.requireNonNullElse(getHeader("Cookie"), "");
        cookies = Cookie.saxToCookie(cookieStr);
        if (requestConfig.isDisableSession()) {
            return;
        }
        String sessionValue = Cookie.getJSessionId(cookieStr, getServerConfig().getSessionId());
        if (sessionValue != null) {
            session = SessionUtil.getSessionById(sessionValue);
        }
        if (Objects.nonNull(session)) {
            return;
        }
        if (!create) {
            return;
        }
        if (cookies == null) {
            cookies = new Cookie[1];
        } else {
            cookies = new Cookie[cookies.length + 1];
        }
        Cookie cookie = buildSessionCookie(sessionValue);
        cookies[cookies.length - 1] = cookie;
        session = new HttpSession(cookie.getValue());
        SessionUtil.sessionMap.put(cookie.getValue(), session);
    }

    private Cookie buildSessionCookie(String sessionValue) {
        Cookie cookie = new Cookie(true);
        if (Objects.isNull(sessionValue) || sessionValue.trim().isEmpty()) {
            cookie.setValue(UUID.randomUUID().toString());
        } else {
            cookie.setValue(sessionValue);
        }
        cookie.setName(getServerConfig().getSessionId());
        cookie.setPath("/");
        return cookie;
    }

    @Override
    public String getParaToStr(String key) {
        Map<String, String[]> map = getParamMap();
        if (map.get(key) != null) {
            try {
                return URLDecoder.decode(map.get(key)[0], requestConfig.getCharSet());
            } catch (UnsupportedEncodingException e) {
                LOGGER.log(Level.SEVERE, "", e);
            }
        }
        return null;
    }

    @Override
    public File getFile(String key) {
        if (files != null) {
            return files.get(key);
        }
        return null;
    }

    @Override
    public UploadedFile getUploadedFile(String key) {
        // getFile also performs lazy decoding in the Servlet adapter.
        File file = getFile(key);
        if (file == null) {
            return null;
        }
        UploadedFile uploaded = uploadedFiles == null ? null : uploadedFiles.get(key);
        return uploaded != null && uploaded.getFile().equals(file)
                ? uploaded : new UploadedFile(key, null, null, file);
    }

    protected void decodeMultipartFiles(byte[] requestBody) throws IOException {
        Map<String, UploadedFile> decoded = HttpRequestDecoderImpl.getUploadedFiles(getServerConfig(), requestBody);
        Map<String, File> decodedFiles = new HashMap<>();
        for (Map.Entry<String, UploadedFile> entry : decoded.entrySet()) {
            decodedFiles.put(entry.getKey(), entry.getValue().getFile());
        }
        uploadedFiles = decoded;
        files = decodedFiles;
    }

    @Override
    public Integer getParaToInt(String key) {
        Map<String, String[]> param = getParamMap();
        String[] values = param.get(key);
        if (Objects.nonNull(values) && values.length > 0) {
            return Integer.parseInt(values[0]);
        }
        return 0;
    }

    @Override
    public Boolean getParaToBool(String key) {
        Map<String, String[]> _paramMap = getParamMap();
        return _paramMap.get(key) != null && ("on".equals(_paramMap.get(key)[0]) || "true".equals(_paramMap.get(key)[0]));
    }

    @Override
    public String getUri() {
        return uri;
    }

    @Override
    public String getFullUrl() {
        if (queryStr == null || queryStr.isEmpty()) {
            return getUrl();
        }
        return getUrl() + "?" + queryStr;
    }

    @Override
    public String getQueryStr() {
        return queryStr;
    }

    @Override
    public Map<String, Object> getAttr() {
        if (attr == null) {
            attr = Collections.synchronizedMap(new HashMap<>());
        }
        return attr;
    }

    @Override
    public String getScheme() {
        String proto = getHeader("X-Forwarded-Proto");
        if (Objects.nonNull(proto)) {
            return proto;
        }
        if (requestConfig.isSsl()) {
            return "https";
        }
        return connectionHandler == null || connectionHandler.isPlain() ? "http" : "https";
    }

    @Override
    public Map<String, String> getHeaderMap() {
        return header;
    }

    /** Stores received body bytes in the same file used by all request readers. */
    protected File appendRequestBody(byte[] handleBytes) throws IOException {
        return appendRequestBody(handleBytes, 0, handleBytes == null ? 0 : handleBytes.length);
    }

    File appendRequestBody(byte[] bytes, int offset, int length) throws IOException {
        if (length == 0) {
            return tmpRequestBodyFile;
        }
        if (Objects.isNull(tmpRequestBodyFile)) {
            tmpRequestBodyFile = FileCacheKit.createRequestTempFile(String.valueOf(getServerConfig().getPort()));
        }
        try (FileOutputStream fileOutputStream = new FileOutputStream(tmpRequestBodyFile, true)) {
            fileOutputStream.write(bytes, offset, length);
        }
        return tmpRequestBodyFile;
    }

    private byte[] getRequestBodyBytes() {
        File tempFile = tmpRequestBodyFile;
        if (Objects.isNull(tempFile) || !tempFile.exists()) {
            return null;
        }
        try {
            if ("chunked".equalsIgnoreCase(getHeader("Transfer-Encoding")) && requestConfig.isEnableRequestChunkedStream()) {
                try (FileInputStream fileInputStream = new FileInputStream(tempFile)) {
                    try {
                        return ChunkedStreamUtils.convertChunkedStream(fileInputStream);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
            return IOUtil.getByteByFile(tempFile);
        } catch (RuntimeException e) {
            //read file lost, ignore exception
            if (Objects.nonNull(e.getCause()) && e.getCause() instanceof NoSuchFileException) {
                return null;
            }
            throw e;
        }
    }

    /** Parses form data once the complete request body has been stored. */
    protected void decodeRequestBody() throws IOException {
        if (method == HttpMethod.CONNECT) {
            return;
        }
        String contentTypeHeader = getHeader("Content-Type");
        if (Objects.isNull(contentTypeHeader) || contentTypeHeader.trim().isEmpty()) {
            return;
        }
        String contentType = contentTypeHeader.split(";")[0];
        if (!"multipart/form-data".equals(contentType)
                && !"application/x-www-form-urlencoded".equals(contentType)) {
            return;
        }
        byte[] requestBody = getRequestBodyBytes();
        if (Objects.isNull(requestBody)) {
            return;
        }
        if ("multipart/form-data".equals(contentType)) {
            decodeMultipartFiles(requestBody);
        } else {
            paramMap.putAll(HttpQueryStringUtils.parseUrlEncodedStrToMap(new String(requestBody)));
        }
    }

    @Override
    public InputStream getInputStream() {
        if (inputStream != null) {
            return inputStream;
        }
        if (tmpRequestBodyFile != null) {
            try {
                inputStream = new FileInputStream(tmpRequestBodyFile);
            } catch (FileNotFoundException e) {
                //e.printStackTrace();
                throw new RuntimeException(e);
            }
        } else {
            inputStream = new ByteArrayInputStream(new byte[]{});
        }
        return inputStream;
    }

    @Override
    public RequestConfig getRequestConfig() {
        return requestConfig;
    }

    @Override
    public Map<String, String[]> decodeParamMap() {
        Map<String, String[]> encodeMap = new HashMap<>();
        for (Map.Entry<String, String[]> entry : getParamMap().entrySet()) {
            String[] strings = new String[entry.getValue().length];
            for (int i = 0; i < entry.getValue().length; i++) {
                try {
                    strings[i] = URLDecoder.decode(entry.getValue()[i], StandardCharsets.UTF_8.name());
                } catch (UnsupportedEncodingException e) {
                    throw new RuntimeException(e);
                }
            }
            encodeMap.put(entry.getKey(), strings);
        }
        return encodeMap;
    }

    @Override
    public ReadWriteSelectorHandler getHandler() {
        return connectionHandler instanceof ReadWriteSelectorHandler ? (ReadWriteSelectorHandler) connectionHandler : null;
    }

    @Override
    public ConnectionHandler getConnectionHandler() {
        return connectionHandler;
    }

    @Override
    public long getCreateTime() {
        return createTime;
    }

    @Override
    public ByteBuffer getInputByteBuffer() {
        byte[] splitBytes = HttpRequestDecoderImpl.SPLIT.getBytes();
        byte[] headerBytes = requestHeaderStr.getBytes();
        byte[] bodyBytes = getRequestBodyByteBuffer().array();
        ByteBuffer buffer = ByteBuffer.allocate(headerBytes.length + splitBytes.length + bodyBytes.length);
        buffer.put(headerBytes);
        buffer.put(splitBytes);
        buffer.put(bodyBytes);
        return buffer;
    }

    @Override
    public ServerConfig getServerConfig() {
        return getApplicationContext().getServerConfig();
    }

    @Override
    public ApplicationContext getApplicationContext() {
        return applicationContext;
    }

    @Override
    public ByteBuffer getRequestBodyByteBuffer() {
        return getRequestBodyByteBuffer(0);
    }

    @Override
    public ByteBuffer getRequestBodyByteBuffer(int offset) {
        lock.lock();
        try {
            if (tmpRequestBodyFile != null && offset >= 0 && offset < tmpRequestBodyFile.length()) {
                try (FileInputStream fileInputStream = new FileInputStream(tmpRequestBodyFile)) {
                    fileInputStream.skip(offset);
                    return ByteBuffer.wrap(IOUtil.getByteByInputStream(fileInputStream));
                }
            } else {
                return ByteBuffer.wrap(new byte[0]);
            }
        } catch (Exception e) {
            if (EnvKit.isDevMode()) {
                LOGGER.warning("Load requestBody error " + e.getMessage());
            }
            return ByteBuffer.wrap(new byte[0]);
        } finally {
            lock.unlock();
        }
    }

    public void deleteTempUploadFiles() {
        lock.lock();
        try {
            if (tmpRequestBodyFile != null) {
                if (inputStream != null) {
                    try {
                        inputStream.close();
                    } catch (IOException e) {
                        LOGGER.log(Level.WARNING, "Close request body stream error", e);
                    } finally {
                        inputStream = null;
                    }
                }
                FileCacheKit.deleteCache(tmpRequestBodyFile);
                tmpRequestBodyFile = null;
            }
            if (files != null) {
                for (File file : files.values()) {
                    FileCacheKit.deleteCache(file);
                }
                files = null;
            }
            uploadedFiles = null;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public String getContextPath() {
        return ObjectUtil.requireNonNullElse(contextPath, "");
    }

    void recordHttpVersion(String[] requestLine) {
        httpVersion = requestLine.length > 2 && HttpVersion.HTTP_1_1.getValue().equals(requestLine[2])
                ? HttpVersion.HTTP_1_1 : HttpVersion.HTTP_1_0;
        versionHeader = requestHeaderStr;
    }

    @Override
    public HttpVersion getHttpVersion() {
        // Subclasses can supply or replace the raw header without using the decoder.
        if (versionHeader != requestHeaderStr) {
            String header = requestHeaderStr == null ? "" : requestHeaderStr;
            int end = header.indexOf("\r\n");
            String line = end < 0 ? header : header.substring(0, end);
            recordHttpVersion(line.split(" "));
        }
        return httpVersion;
    }
}
