package com.hibegin.http.io;

import com.hibegin.http.server.execption.BadRequestException;
import com.hibegin.http.server.execption.RequestBodyTooLargeException;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public class ChunkedStreamUtils {

    public static byte[] convertChunkedStream(InputStream chunkedStream) throws IOException {
        Framing framing = new Framing(Integer.MAX_VALUE, Integer.MAX_VALUE);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        while (!framing.isComplete()) {
            int length = chunkedStream.read(buffer);
            if (length < 0) {
                throw new EOFException("Incomplete chunked body");
            }
            framing.consume(buffer, 0, length, body);
        }
        return body.toByteArray();
    }

    /** Finds the end of a chunked HTTP body across successive reads. */
    public static final class Framing {
        private enum State { SIZE, DATA, DATA_CR, DATA_LF, TRAILERS, COMPLETE }

        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private final long maxBodySize;
        private final int maxLineSize;
        private State state = State.SIZE;
        private boolean foundCR;
        private long dataRemaining;
        private long bodySize;
        private long trailerSize;

        public Framing(long maxBodySize, int maxLineSize) {
            this.maxBodySize = maxBodySize;
            this.maxLineSize = maxLineSize;
        }

        public boolean isComplete() {
            return state == State.COMPLETE;
        }

        public int consume(byte[] bytes) {
            return consume(bytes, 0);
        }

        /** Returns the number of chunk-framing and payload bytes consumed from offset. */
        public int consume(byte[] bytes, int offset) {
            return consume(bytes, offset, bytes.length, null);
        }

        private int consume(byte[] bytes, int start, int end, ByteArrayOutputStream output) {
            int offset = start;
            while (offset < end && !isComplete()) {
                switch (state) {
                    case DATA:
                        int count = (int) Math.min(end - offset, dataRemaining);
                        if (output != null) {
                            output.write(bytes, offset, count);
                        }
                        offset += count;
                        dataRemaining -= count;
                        if (dataRemaining == 0) {
                            state = State.DATA_CR;
                        }
                        break;
                    case DATA_CR:
                        requireByte(bytes[offset++], '\r');
                        state = State.DATA_LF;
                        break;
                    case DATA_LF:
                        requireByte(bytes[offset++], '\n');
                        state = State.SIZE;
                        break;
                    default:
                        acceptLineByte(bytes[offset++]);
                }
            }
            return offset - start;
        }

        private void acceptLineByte(byte value) {
            if (state == State.TRAILERS && ++trailerSize > maxLineSize) {
                throw new RequestBodyTooLargeException("Chunk trailers exceed the configured header limit");
            }
            if (foundCR) {
                requireByte(value, '\n');
                if (state == State.SIZE) {
                    readChunkSize();
                } else if (line.size() == 0) {
                    state = State.COMPLETE;
                }
                line.reset();
                foundCR = false;
            } else if (value == '\r') {
                foundCR = true;
            } else {
                if (value == '\n') {
                    throw new BadRequestException("Invalid chunk line ending");
                }
                if (line.size() >= maxLineSize) {
                    throw new RequestBodyTooLargeException("Chunk line exceeds the configured header limit");
                }
                line.write(value);
            }
        }

        private void readChunkSize() {
            String value = new String(line.toByteArray(), StandardCharsets.US_ASCII);
            int extension = value.indexOf(';');
            String size = extension < 0 ? value : value.substring(0, extension);
            if (size.isEmpty() || !size.chars().allMatch(c -> Character.digit(c, 16) >= 0)) {
                throw new BadRequestException("Invalid chunk size");
            }
            try {
                dataRemaining = Long.parseLong(size, 16);
            } catch (NumberFormatException e) {
                throw new RequestBodyTooLargeException("Chunk exceeds the configured body limit");
            }
            if (dataRemaining > maxBodySize - bodySize) {
                throw new RequestBodyTooLargeException("Chunked request body exceeds the configured limit");
            }
            bodySize += dataRemaining;
            state = dataRemaining == 0 ? State.TRAILERS : State.DATA;
        }

        private static void requireByte(byte actual, char expected) {
            if (actual != expected) {
                throw new BadRequestException("Invalid chunk line ending");
            }
        }
    }
}
