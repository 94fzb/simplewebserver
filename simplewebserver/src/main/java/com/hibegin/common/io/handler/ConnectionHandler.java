package com.hibegin.common.io.handler;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;

/** Writes to a connection and exposes its lifecycle and peer information. */
public interface ConnectionHandler {

    /** Writes the remaining bytes before returning or throws if the write fails. */
    void handleWrite(ByteBuffer bytes) throws IOException;

    boolean isOpen();

    void close();

    /** Returns the actual peer address, if known. */
    default InetSocketAddress getRemoteAddress() {
        return null;
    }

    default boolean isPlain() {
        return true;
    }
}
