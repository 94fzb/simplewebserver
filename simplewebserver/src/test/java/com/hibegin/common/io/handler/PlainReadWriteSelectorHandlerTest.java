package com.hibegin.common.io.handler;

import org.junit.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;

import static org.junit.Assert.*;

public class PlainReadWriteSelectorHandlerTest {
    @Test
    public void reusesSmallScratchBufferAndGivesEachReadIndependentBytes() throws Exception {
        try (ServerSocketChannel listener = ServerSocketChannel.open(); Selector selector = Selector.open()) {
            listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            try (SocketChannel client = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel peer = listener.accept()) {
                PlainReadWriteSelectorHandler handler = new PlainReadWriteSelectorHandler(selector, peer);
                for (int i = 0; i < 8; i++) {
                    exchange(client, handler, (byte) i);
                }
                assertEquals(2048, handler.requestBbAllocator.currentSize());
                ByteBuffer first = exchange(client, handler, (byte) 42);
                ByteBuffer second = exchange(client, handler, (byte) 17);
                assertEquals(0, handler.requestBB.capacity());
                assertArrayEquals(new byte[]{42}, first.array());
                assertArrayEquals(new byte[]{17}, second.array());
                handler.close();
                assertEquals(0, handler.requestBB.capacity());
            }
        }
    }

    private ByteBuffer exchange(SocketChannel sender, PlainReadWriteSelectorHandler receiver, byte value) throws Exception {
        ByteBuffer bytes = ByteBuffer.wrap(new byte[]{value});
        while (bytes.hasRemaining()) {
            sender.write(bytes);
        }
        return receiver.handleRead();
    }
}
