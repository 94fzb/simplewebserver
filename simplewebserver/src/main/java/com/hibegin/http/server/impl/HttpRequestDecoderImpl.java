package com.hibegin.http.server.impl;

import com.hibegin.common.io.handler.ConnectionHandler;
import com.hibegin.common.io.handler.ReadWriteSelectorHandler;
import com.hibegin.common.util.*;
import com.hibegin.http.HttpMethod;
import com.hibegin.http.io.ChunkedStreamUtils;
import com.hibegin.http.server.ApplicationContext;
import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.api.HttpRequestDeCoder;
import com.hibegin.http.server.api.HttpRequestDecodeListener;
import com.hibegin.http.server.api.UploadedFile;
import com.hibegin.http.server.config.ConfigKit;
import com.hibegin.http.server.config.RequestConfig;
import com.hibegin.http.server.config.ServerConfig;
import com.hibegin.http.server.execption.BadRequestException;
import com.hibegin.http.server.execption.RequestBodyTooLargeException;
import com.hibegin.http.server.util.FileCacheKit;
import com.hibegin.http.server.util.HttpQueryStringUtils;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class HttpRequestDecoderImpl implements HttpRequestDeCoder {

    private static final String CRLF = "\r\n";
    static final String SPLIT = CRLF + CRLF;
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final Logger LOGGER = LoggerUtil.getLogger(HttpRequestDecoderImpl.class);
    private static final Pattern DISPOSITION_PARAMETER = Pattern.compile(
            "(?:^|;)\\s*([^=;\\s]+)\\s*=\\s*(?:\"((?:\\\\.|[^\"\\\\])*)\"|([^;]*))");
    private SimpleHttpRequest request;
    private ByteArrayOutputStream partialHeader;
    private int delimiterBytes;
    private final RequestConfig requestConfig;
    private final ApplicationContext applicationContext;
    private final ConnectionHandler connectionHandler;
    private boolean headersComplete;
    private long bodyRemaining;
    private ChunkedStreamUtils.Framing chunkedBody;

    public HttpRequestDecoderImpl(RequestConfig requestConfig, ApplicationContext applicationContext, ReadWriteSelectorHandler handler) {
        this(requestConfig, applicationContext, (ConnectionHandler) handler);
    }

    public HttpRequestDecoderImpl(RequestConfig requestConfig, ApplicationContext applicationContext, ConnectionHandler connectionHandler) {
        this.requestConfig = requestConfig;
        this.applicationContext = applicationContext;
        this.connectionHandler = connectionHandler;
    }

    @Override
    public ReadWriteSelectorHandler getHandler() {
        return connectionHandler instanceof ReadWriteSelectorHandler ? (ReadWriteSelectorHandler) connectionHandler : null;
    }

    private int readHeader(byte[] bytes) throws Exception {
        int previous = partialHeader == null ? 0 : partialHeader.size();
        int limit = requestConfig.getMaxRequestHeaderSize();
        int offset = 0;
        int matched = delimiterBytes;
        while (offset < bytes.length && matched < SPLIT.length()) {
            byte value = bytes[offset++];
            if (value == SPLIT.charAt(matched)) {
                matched++;
            } else {
                matched = value == '\r' ? 1 : 0;
            }
            // A partial CRLF CRLF only counts towards the limit if it stops matching.
            if (offset - matched > limit - previous) {
                throw new RequestBodyTooLargeException("The HTTP header exceeds " + limit + " bytes");
            }
        }
        if (matched < SPLIT.length()) {
            if (partialHeader == null) {
                partialHeader = new ByteArrayOutputStream(bytes.length);
            }
            partialHeader.write(bytes, 0, bytes.length);
            delimiterBytes = matched;
            return -1;
        }
        int length = previous + offset - SPLIT.length();
        if (partialHeader == null) {
            parseProtocolHeader(new String(bytes, 0, length));
        } else {
            partialHeader.write(bytes, 0, offset);
            parseProtocolHeader(new String(partialHeader.toByteArray(), 0, length));
            partialHeader = null;
        }
        return offset;
    }

    @Override
    public Map.Entry<Boolean, ByteBuffer> doDecode(ByteBuffer byteBuffer) throws Exception {
        if (request == null) {
            request = new SimpleHttpRequest(connectionHandler, applicationContext, requestConfig);
        }
        byte[] bytes;
        // Legacy callers can pass a heap buffer immediately after filling its entire array.
        if (byteBuffer.hasArray() && byteBuffer.arrayOffset() == 0 && byteBuffer.limit() == byteBuffer.array().length
                && (byteBuffer.position() == 0 || !byteBuffer.hasRemaining())) {
            bytes = byteBuffer.array();
        } else {
            bytes = new byte[byteBuffer.remaining()];
            byteBuffer.slice().get(bytes);
        }
        int offset = 0;
        if (!headersComplete) {
            offset = readHeader(bytes);
            if (offset < 0) {
                return new AbstractMap.SimpleEntry<>(false, ByteBuffer.wrap(EMPTY_BYTES));
            }
            String transferEncoding = request.getHeader("Transfer-Encoding");
            if (transferEncoding != null && request.method != HttpMethod.CONNECT) {
                String lastCoding = transferEncoding.substring(transferEncoding.lastIndexOf(',') + 1).trim();
                if (!"chunked".equalsIgnoreCase(lastCoding) || request.getHeader("Content-Length") != null) {
                    throw new BadRequestException("Invalid request body framing");
                }
                chunkedBody = new ChunkedStreamUtils.Framing(requestConfig.getMaxRequestBodySize(), requestConfig.getMaxRequestHeaderSize());
            }
            headersComplete = true;
        }
        return saveRequestBodyBytes(bytes, offset);
    }

    private Map.Entry<Boolean, ByteBuffer> saveRequestBodyBytes(byte[] bytes, int offset) throws IOException {
        int available = bytes.length - offset;
        int consumed;
        boolean complete;
        if (chunkedBody != null) {
            consumed = chunkedBody.consume(bytes, offset);
            complete = chunkedBody.isComplete();
        } else if (request.method == HttpMethod.CONNECT) {
            consumed = available;
            complete = true;
        } else {
            consumed = (int) Math.min(bodyRemaining, available);
            bodyRemaining -= consumed;
            complete = bodyRemaining == 0;
        }
        if (consumed > 0) {
            try {
                request.appendRequestBody(bytes, offset, consumed);
            } finally {
                HttpRequestDecodeListener listener = applicationContext.getServerConfig().getHttpRequestDecodeListener();
                if (listener != null) {
                    byte[] body = consumed == bytes.length ? bytes : BytesUtil.subBytes(bytes, offset, consumed);
                    listener.decodeRequestBodyBytesAfter(request, body);
                }
            }
        }
        if (!complete) {
            return new AbstractMap.SimpleEntry<>(false, ByteBuffer.wrap(EMPTY_BYTES));
        }
        request.decodeRequestBody();
        byte[] remaining = consumed == available ? EMPTY_BYTES : BytesUtil.subBytes(bytes, offset + consumed, available - consumed);
        return new AbstractMap.SimpleEntry<>(true, ByteBuffer.wrap(remaining));
    }

    private void parseProtocolHeader(String header) throws Exception {
        int lineEnd = header.indexOf(CRLF);
        if (lineEnd < 0) {
            lineEnd = header.length();
        }
        String requestLine = header.substring(0, lineEnd);
        request.method = HttpMethod.parseHttpMethodByRequestLine(requestLine);
        request.requestHeaderStr = header;
        request.header.clear();
        String[] protocolHeaderArr = requestLine.split(" ");
        if (protocolHeaderArr.length < 2 || protocolHeaderArr[1].isEmpty()) {
            throw new BadRequestException("Missing request target");
        }
        request.recordHttpVersion(protocolHeaderArr);
        String tUrl = request.uri = protocolHeaderArr[1];
        // just for some proxy-client
        if (tUrl.startsWith(request.getScheme() + "://")) {
            tUrl = tUrl.substring((request.getScheme() + "://").length());
            if (tUrl.contains("/")) {
                request.header.put("Host", tUrl.substring(0, tUrl.indexOf("/")));
                tUrl = tUrl.substring(tUrl.indexOf("/"));
            } else {
                request.header.put("Host", tUrl);
                tUrl = "/";
            }
        }
        if (tUrl.contains("?")) {
            request.uri = tUrl.substring(0, tUrl.indexOf("?"));
            request.queryStr = tUrl.substring(tUrl.indexOf("?") + 1);
        } else {
            request.uri = tUrl;
            request.queryStr = "";
        }
        request.paramMap = HttpQueryStringUtils.parseUrlEncodedStrToMap(request.queryStr);
        while (lineEnd < header.length()) {
            int lineStart = lineEnd + CRLF.length();
            lineEnd = header.indexOf(CRLF, lineStart);
            if (lineEnd < 0) {
                lineEnd = header.length();
            }
            putHeaderField(header, lineStart, lineEnd);
        }
        request.uri = handleRequestUri(request.uri);
        bodyRemaining = getContentLength();
        if (bodyRemaining > requestConfig.getMaxRequestBodySize()) {
            throw new RequestBodyTooLargeException("The Content-Length outside the max upload size " + ConfigKit.getMaxRequestBodySize());
        }
    }

    private String handleRequestUri(String requestUri) {
        if (requestUri.contains("/")) {
            if (!request.getContextPath().isEmpty() && !requestUri.startsWith(request.getContextPath())) {
                request.contextPath = "";
                return UrlDecodeUtils.decodePath(request.uri.substring(request.uri.indexOf("/")), request.getRequestConfig().getCharSet());
            }
            if (requestUri.equals(request.getContextPath())) {
                return "/";
            } else {
                return UrlDecodeUtils.decodePath(request.uri.substring(request.uri.indexOf("/")).substring(request.getContextPath().length()), request.getRequestConfig().getCharSet());
            }
        } else {
            request.getHeaderMap().put("Host", request.uri);
            return "/";
        }
    }

    private long getContentLength() {
        String length = request.getHeader("Content-Length");
        if (length == null) {
            return 0;
        }
        if (length.isEmpty() || !length.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new BadRequestException("Invalid Content-Length");
        }
        try {
            return Long.parseLong(length);
        } catch (NumberFormatException e) {
            throw new RequestBodyTooLargeException("The Content-Length exceeds the configured limit");
        }
    }

    private void putHeaderField(String header, int start, int end) {
        int colon = header.indexOf(':', start);
        if (colon <= start || colon >= end) {
            throw new BadRequestException("Invalid request header");
        }
        String key = header.substring(start, colon);
        if (key.indexOf(' ') >= 0 || key.indexOf('\t') >= 0) {
            throw new BadRequestException("Invalid request header name");
        }
        int valueStart = colon + 1;
        while (valueStart < end && (header.charAt(valueStart) == ' ' || header.charAt(valueStart) == '\t')) {
            valueStart++;
        }
        String value = header.substring(valueStart, end).trim();
        if ("Content-Length".equalsIgnoreCase(key) || "Transfer-Encoding".equalsIgnoreCase(key)) {
            String previous = request.getHeader(key);
            if (previous != null) {
                if ("Content-Length".equalsIgnoreCase(key) && previous.equals(value)) return;
                throw new BadRequestException("Conflicting request body framing");
            }
        }
        request.header.put(key, value);
    }

    public static String getFileExtension(String filename) {
        int lastDotIndex = filename.lastIndexOf(".");
        if (lastDotIndex != -1 && lastDotIndex < filename.length() - 1) {
            return filename.substring(lastDotIndex + 1);
        }
        return null;
    }

    /**
     * //FIXME 不支持多文件上传，不支持这里有其他属性字段
     *
     * @param serverConfig
     * @param requestBody
     * @return
     * @throws IOException
     */
    public static Map<String, File> getFiles(ServerConfig serverConfig, byte[] requestBody) throws IOException {
        Map<String, File> files = new HashMap<>();
        for (Map.Entry<String, UploadedFile> entry : getUploadedFiles(serverConfig, requestBody).entrySet()) {
            files.put(entry.getKey(), entry.getValue().getFile());
        }
        return files;
    }

    /** Retains metadata from the existing single-file multipart decoder. */
    public static Map<String, UploadedFile> getUploadedFiles(ServerConfig serverConfig, byte[] requestBody) throws IOException {
        StringBuilder sb = new StringBuilder();
        Map<String, String> headerMap = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        try (BufferedReader bin = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(requestBody), StandardCharsets.UTF_8))) {
            String headerStr;
            while ((headerStr = bin.readLine()) != null && !headerStr.isEmpty()) {
                sb.append(headerStr).append(CRLF);
                int colon = headerStr.indexOf(':');
                if (colon > 0) {
                    headerMap.put(headerStr.substring(0, colon).trim(), headerStr.substring(colon + 1).trim());
                }
            }
        } catch (IOException e) {
            LOGGER.log(Level.SEVERE, "", e);
        }
        String contentDisposition = headerMap.get("Content-Disposition");
        Map<String, UploadedFile> fileMap = new HashMap<>();
        if (Objects.isNull(contentDisposition)) {
            return fileMap;
        }
        String inputKeyName = dispositionParameter(contentDisposition, "name");
        if (inputKeyName == null || inputKeyName.isEmpty()) {
            throw new IOException("Multipart file is missing its field name");
        }
        String inputFileName = dispositionParameter(contentDisposition, "filename");
        String ext = inputFileName == null ? null : getFileExtension(inputFileName);
        // Keep client paths and other filename characters out of the temporary path.
        if (ext != null && !ext.matches("[A-Za-z0-9]{1,16}")) {
            ext = null;
        }
        int length1 = sb.toString().split(CRLF)[0].getBytes(StandardCharsets.UTF_8).length + CRLF.length();
        int length2 = sb.toString().getBytes(StandardCharsets.UTF_8).length + 2;
        int dataLength = requestBody.length - length1 - length2 - SPLIT.getBytes().length;
        File file = FileCacheKit.generatorRequestTempFile(serverConfig.getPort() + (Objects.isNull(ext) ? "" : "." + ext), BytesUtil.subBytes(requestBody, length2, dataLength));

        fileMap.put(inputKeyName, new UploadedFile(inputKeyName, inputFileName, headerMap.get("Content-Type"), file));
        return fileMap;
    }

    private static String dispositionParameter(String header, String name) {
        Matcher matcher = DISPOSITION_PARAMETER.matcher(header);
        while (matcher.find()) {
            if (name.equalsIgnoreCase(matcher.group(1))) {
                String quoted = matcher.group(2);
                return quoted == null ? matcher.group(3).trim()
                        : quoted.replace("\\\"", "\"").replace("\\\\", "\\");
            }
        }
        return null;
    }

    @Override
    public HttpRequest getRequest() {
        return request;
    }

    @Override
    public void doNext() {
        partialHeader = null;
        delimiterBytes = 0;
        request = null;
        headersComplete = false;
        bodyRemaining = 0;
        chunkedBody = null;
    }
}
