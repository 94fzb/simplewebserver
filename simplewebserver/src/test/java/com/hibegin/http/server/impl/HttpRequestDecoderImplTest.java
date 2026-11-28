package com.hibegin.http.server.impl;

import com.hibegin.common.util.IOUtil;
import com.hibegin.http.HttpVersion;
import com.hibegin.http.server.ApplicationContext;
import com.hibegin.http.server.config.RequestConfig;
import com.hibegin.http.server.config.ServerConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HttpRequestDecoderImplTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private String oldTempPath;

    @Before
    public void setUp() {
        oldTempPath = System.getProperty("sws.temp.path");
        System.setProperty("sws.temp.path", temporaryFolder.getRoot().getAbsolutePath());
    }

    @After
    public void tearDown() {
        if (oldTempPath == null) {
            System.clearProperty("sws.temp.path");
        } else {
            System.setProperty("sws.temp.path", oldTempPath);
        }
    }

    @Test
    public void readsFragmentedHeaderLinesDirectlyIntoTheRequest() throws Exception {
        HttpRequestDecoderImpl decoder = decoder();
        assertFalse(decoder.doDecode(StandardCharsets.US_ASCII.encode(
                "GET /notes%20and+more HTTP/1.1\r\nX-Label: first\r\nX-Empty: \r")).getKey());
        assertTrue(decoder.doDecode(StandardCharsets.US_ASCII.encode(
                "\nX-Label:   last: value  \r\nHost: localhost\r\n\r\n")).getKey());
        assertEquals("/notes and+more", decoder.getRequest().getUri());
        assertEquals("last: value", decoder.getRequest().getHeader("x-label"));
        assertEquals("", decoder.getRequest().getHeader("X-Empty"));
        assertEquals("localhost", decoder.getRequest().getHeader("Host"));
    }

    @Test
    public void readsARequestLineWithoutHeaderFields() throws Exception {
        HttpRequestDecoderImpl decoder = decoder();
        assertTrue(decoder.doDecode(StandardCharsets.US_ASCII.encode("GET /plain+path HTTP/1.0\r\n\r\n")).getKey());
        assertEquals("/plain+path", decoder.getRequest().getUri());
        assertEquals(HttpVersion.HTTP_1_0, decoder.getRequest().getHttpVersion());
        assertTrue(decoder.getRequest().getHeaderMap().isEmpty());
    }

    @Test
    public void versionFollowsTheRequestLineAndReplacementHeaders() throws Exception {
        HttpRequestDecoderImpl decoder = decoder();
        decoder.doDecode(StandardCharsets.US_ASCII.encode("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n"));
        SimpleHttpRequest request = (SimpleHttpRequest) decoder.getRequest();
        assertEquals(HttpVersion.HTTP_1_1, request.getHttpVersion());
        request.requestHeaderStr = "GET / HTTP/1.0\r\nX-Note: HTTP/1.1";
        assertEquals(HttpVersion.HTTP_1_0, request.getHttpVersion());
        request.requestHeaderStr = "GET / HTTP/1.1";
        assertEquals(HttpVersion.HTTP_1_1, request.getHttpVersion());
        request.requestHeaderStr = null;
        assertEquals(HttpVersion.HTTP_1_0, request.getHttpVersion());

        decoder.doNext();
        decoder.doDecode(StandardCharsets.US_ASCII.encode("GET / HTTP/1.0\r\nHost: localhost\r\n\r\n"));
        assertEquals(HttpVersion.HTTP_1_0, decoder.getRequest().getHttpVersion());
    }

    @Test
    public void connectBodyRemainsStreamableWithoutFormParsing() throws Exception {
        HttpRequestDecoderImpl decoder = decoder();
        decoder.doDecode(ByteBuffer.wrap((
                "CONNECT example.com:443 HTTP/1.1\r\n"
                        + "Host: example.com:443\r\n"
                        + "Content-Type: application/x-www-form-urlencoded\r\n"
                        + "\r\n").getBytes(StandardCharsets.UTF_8)));

        byte[] tunnelData = "secret=value".getBytes(StandardCharsets.UTF_8);
        decoder.doDecode(ByteBuffer.wrap(tunnelData));

        assertFalse(decoder.getRequest().getParamMap().containsKey("secret"));
        try (InputStream inputStream = decoder.getRequest().getInputStream()) {
            assertArrayEquals(tunnelData, IOUtil.getByteByInputStream(inputStream));
        }
    }

    @Test
    public void urlEncodedBodyStillPopulatesParameters() throws Exception {
        HttpRequestDecoderImpl decoder = decoder();
        byte[] body = "name=value".getBytes(StandardCharsets.UTF_8);

        decoder.doDecode(ByteBuffer.wrap((
                "POST /submit HTTP/1.1\r\n"
                        + "Host: example.com\r\n"
                        + "Content-Type: application/x-www-form-urlencoded\r\n"
                        + "Content-Length: " + body.length + "\r\n"
                        + "\r\n"
                        + new String(body, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8)));

        assertEquals("value", decoder.getRequest().getParamMap().get("name")[0]);
    }

    @Test
    public void unsupportedContentTypeDoesNotReadTempFile() throws Exception {
        ServerConfig serverConfig = serverConfig();
        serverConfig.setHttpRequestDecodeListener((request, bytes) ->
                ((SimpleHttpRequest) request).tmpRequestBodyFile = temporaryFolder.getRoot());
        HttpRequestDecoderImpl decoder = decoder(serverConfig);
        byte[] body = "{\"name\":\"value\"}".getBytes(StandardCharsets.UTF_8);

        decoder.doDecode(ByteBuffer.wrap((
                "POST /submit HTTP/1.1\r\n"
                        + "Host: example.com\r\n"
                        + "Content-Type: application/json\r\n"
                        + "Content-Length: " + body.length + "\r\n"
                        + "\r\n"
                        + new String(body, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8)));

        assertFalse(decoder.getRequest().getParamMap().containsKey("name"));
    }

    @Test
    public void splitBodyIsStoredCompletelyBeforeFormParsing() throws Exception {
        HttpRequestDecoderImpl decoder = decoder();
        byte[] body = "name=value".getBytes(StandardCharsets.UTF_8);
        assertFalse(decoder.doDecode(ByteBuffer.wrap((
                "POST /submit HTTP/1.1\r\n"
                        + "Host: example.com\r\n"
                        + "Content-Type: application/x-www-form-urlencoded\r\n"
                        + "Content-Length: " + body.length + "\r\n\r\nname=")
                .getBytes(StandardCharsets.UTF_8))).getKey());
        assertFalse(decoder.getRequest().getParamMap().containsKey("name"));

        assertTrue(decoder.doDecode(ByteBuffer.wrap("value".getBytes(StandardCharsets.UTF_8))).getKey());
        assertArrayEquals(body, decoder.getRequest().getRequestBodyByteBuffer().array());
        assertEquals("value", decoder.getRequest().getParamMap().get("name")[0]);
        ((SimpleHttpRequest) decoder.getRequest()).deleteTempUploadFiles();
    }

    @Test
    public void chunkedFormParsingKeepsRawBodyReadable() throws Exception {
        RequestConfig requestConfig = new RequestConfig();
        requestConfig.setEnableRequestChunkedStream(true);
        requestConfig.setMaxRequestBodySize(1024 * 1024);
        HttpRequestDecoderImpl decoder = new HttpRequestDecoderImpl(
                requestConfig, new ApplicationContext(serverConfig()), null);
        String body = "a\r\nname=value\r\n0\r\n\r\n";
        assertTrue(decoder.doDecode(ByteBuffer.wrap((
                "POST /submit HTTP/1.1\r\n"
                        + "Host: example.com\r\n"
                        + "Content-Type: application/x-www-form-urlencoded\r\n"
                        + "Transfer-Encoding: chunked\r\n\r\n" + body)
                .getBytes(StandardCharsets.UTF_8))).getKey());

        assertEquals("value", decoder.getRequest().getParamMap().get("name")[0]);
        assertArrayEquals(body.getBytes(StandardCharsets.UTF_8),
                decoder.getRequest().getRequestBodyByteBuffer().array());
        ((SimpleHttpRequest) decoder.getRequest()).deleteTempUploadFiles();
    }

    private HttpRequestDecoderImpl decoder() {
        return decoder(serverConfig());
    }

    private HttpRequestDecoderImpl decoder(ServerConfig serverConfig) {
        RequestConfig requestConfig = new RequestConfig();
        requestConfig.setMaxRequestBodySize(1024 * 1024);
        return new HttpRequestDecoderImpl(
                requestConfig, new ApplicationContext(serverConfig), null);
    }

    private ServerConfig serverConfig() {
        ServerConfig serverConfig = new ServerConfig();
        serverConfig.setPort(18080);
        return serverConfig;
    }
}
