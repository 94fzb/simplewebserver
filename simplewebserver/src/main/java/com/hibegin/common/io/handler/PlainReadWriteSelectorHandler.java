package com.hibegin.common.io.handler;

import com.hibegin.common.util.LoggerUtil;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

public class PlainReadWriteSelectorHandler implements ReadWriteSelectorHandler {

    private static final Logger LOGGER = LoggerUtil.getLogger(PlainReadWriteSelectorHandler.class);
    private static final int INIT_REQUEST_BB_SIZE = 8 * 1024;
    private static final int MIN_REQUEST_BB_SIZE = 2 * 1024;
    private static final int MAX_REQUEST_BB_SIZE = 512 * 1024;
    private static final ThreadLocal<ByteBuffer> SMALL_READ_BUFFER =
            ThreadLocal.withInitial(() -> ByteBuffer.allocate(MIN_REQUEST_BB_SIZE));
    protected final AdaptiveBufferAllocator requestBbAllocator;
    protected final ReentrantLock writeLock = new ReentrantLock();
    protected final ReentrantLock readLock = new ReentrantLock();
    protected ByteBuffer requestBB;
    protected SocketChannel sc;
    protected final Selector selector;

    public PlainReadWriteSelectorHandler(Selector selector, SocketChannel sc) {
        this(selector, sc, MAX_REQUEST_BB_SIZE);
    }

    public PlainReadWriteSelectorHandler(Selector selector, SocketChannel sc, int maxRequestBbSize) {
        this.sc = sc;
        this.requestBbAllocator = new AdaptiveBufferAllocator(MIN_REQUEST_BB_SIZE, INIT_REQUEST_BB_SIZE, Math.max(maxRequestBbSize, MAX_REQUEST_BB_SIZE));
        this.requestBB = requestBbAllocator.allocateByteBuffer();
        this.selector = selector;
    }

    @Override
    public boolean isPlain() {
        return true;
    }

    @Override
    public void handleWrite(ByteBuffer byteBuffer) throws IOException {
        writeLock.lock();
        try {
            while (byteBuffer.hasRemaining() && sc.isOpen()) {
                int len = sc.write(byteBuffer);
                if (len < 0) {
                    throw new EOFException();
                }
            }
        } finally {
            writeLock.unlock();
        }

    }


    @Override
    public ByteBuffer handleRead() throws IOException {
        readLock.lock();
        try {
            ByteBuffer input = readBuffer();
            int length = sc.read(input);
            if (length == 0) {
                return ByteBuffer.allocate(0);
            }
            if (length != -1) {
                ByteBuffer byteBuffer = ByteBuffer.allocate(length);
                byteBuffer.put(input.array(), 0, length);
                flushRequestBB(length);
                //System.out.println("bufferAllocator = " + bufferAllocator.currentSize());
                return byteBuffer;
            }
            throw new EOFException();
        } catch (IOException e) {
            close();
            throw e;
        } finally {
            readLock.unlock();
        }
    }

    private ByteBuffer readBuffer() {
        // The selector uses this scratch space only until handleRead copies the bytes for decoding.
        // Custom and TLS handlers own their buffers through initRequestBB().
        if (getClass() == PlainReadWriteSelectorHandler.class && requestBB.capacity() == 0
                && requestBbAllocator.currentSize() == MIN_REQUEST_BB_SIZE) {
            ByteBuffer scratch = SMALL_READ_BUFFER.get();
            scratch.clear();
            return scratch;
        }
        initRequestBB();
        return requestBB;
    }

    protected void initRequestBB() {
        if (requestBB.capacity() > 0) {
            return;
        }
        //Expand buffer for large request
        requestBB = requestBbAllocator.allocateByteBuffer();
    }


    @Override
    public void close() {
        try {
            if (!sc.isOpen()) {
                return;
            }
            SelectionKey sk = sc.keyFor(selector);
            if (sk != null) {
                sk.cancel();
            }
            sc.close();
            selector.wakeup();
        } catch (IOException e) {
            LOGGER.log(Level.SEVERE, "close SocketChannel", e);
        } finally {
            requestBB = ByteBuffer.allocate(0);
        }
    }

    @Override
    public SocketChannel getChannel() {
        return sc;
    }

    protected void cleanRequestBB() {
        requestBB = ByteBuffer.allocate(0);
    }

    protected void flushRequestBB(int lastReadLength) {
        readLock.lock();
        try {
            requestBbAllocator.record(lastReadLength);
            if (requestBB.capacity() > 0) {
                cleanRequestBB();
            }
        } finally {
            readLock.unlock();
        }
    }
}
