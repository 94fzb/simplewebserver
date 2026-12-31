package com.hibegin.http.server.handler;

import com.hibegin.common.AbstractStorable;
import com.hibegin.common.util.IOUtil;
import com.hibegin.http.server.util.FileCacheKit;

import java.io.File;
import java.nio.channels.SelectionKey;
import java.util.concurrent.atomic.AtomicLong;

class RequestEventStorable extends AbstractStorable<RequestEvent> {

    private static final AtomicLong FILE_ID = new AtomicLong();
    private final SelectionKey selectionKey;
    private final Integer port;
    private String generatedFileName;

    RequestEventStorable(Integer port, byte[] requestBytes) {
        super(new RequestEvent(null, requestBytes), null);
        this.selectionKey = null;
        this.port = port;
    }

    RequestEventStorable(byte[] requestBytes, String fileName) {
        this(null, requestBytes, fileName);
    }

    public RequestEventStorable(SelectionKey key, byte[] requestBytes, String fileName) {
        super(new RequestEvent(key, requestBytes), fileName);
        this.selectionKey = key;
        this.port = null;
    }

    @Override
    public synchronized String getTempFileName() {
        if (tempFileName != null) return tempFileName;
        if (generatedFileName == null) {
            generatedFileName = FileCacheKit.SERVER_WEB_SERVER_TEMP_FILE_PREFIX + "req-event-" + System.currentTimeMillis()
                    + "-" + FILE_ID.incrementAndGet() + FileCacheKit.suffix(String.valueOf(port));
        }
        return generatedFileName;
    }

    @Override
    protected long getDataSize(RequestEvent data) {
        return data.getRequestBody().length;
    }

    @Override
    protected File serializeToFile(RequestEvent data, String filePath) {
        File file = new File(filePath, getTempFileName());
        IOUtil.writeBytesToFile(data.getRequestBody(), file);
        return file;
    }

    @Override
    protected RequestEvent deserialize(byte[] bytes) {
        return new RequestEvent(selectionKey, bytes);
    }
}
