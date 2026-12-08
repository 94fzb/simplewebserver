package com.hibegin.common.io.handler;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;

public interface ReadWriteSelectorHandler extends ConnectionHandler {
    @Override
    void handleWrite(ByteBuffer byteBuffer) throws IOException;

    ByteBuffer handleRead() throws IOException;

    @Override
    void close();

    SocketChannel getChannel();

    @Override
    boolean isPlain();

    @Override
    default boolean isOpen() {
        SocketChannel channel = getChannel();
        return channel != null && channel.isOpen();
    }

    @Override
    default InetSocketAddress getRemoteAddress() {
        SocketChannel channel = getChannel();
        SocketAddress address = channel == null ? null : channel.socket().getRemoteSocketAddress();
        return address instanceof InetSocketAddress ? (InetSocketAddress) address : null;
    }
}
