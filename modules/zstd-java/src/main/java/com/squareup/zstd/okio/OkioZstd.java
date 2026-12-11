package com.squareup.zstd.okio;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import okio.Buffer;
import okio.BufferedSink;
import okio.ForwardingSource;
import okio.Okio;
import okio.Sink;
import okio.Source;
import okio.Timeout;
import org.replikativ.zstd.MalformedInputException;
import org.replikativ.zstd.ZstdJavaInputStream;
import org.replikativ.zstd.ZstdJavaOutputStream;

/** Okio entry points used by compiled extensions and okhttp-zstd. */
public final class OkioZstd {
    private OkioZstd() {}

    public static Source zstdDecompress(Source source) {
        Source decoded = Okio.source(new ZstdJavaInputStream(Okio.buffer(source).inputStream()));
        return new ForwardingSource(decoded) {
            private boolean closed;

            @Override
            public long read(Buffer sink, long byteCount) throws IOException {
                if (byteCount < 0) throw new IllegalArgumentException("byteCount < 0: " + byteCount);
                if (closed) throw new IllegalStateException("closed");
                if (byteCount == 0) return 0;
                try {
                    return super.read(sink, byteCount);
                } catch (MalformedInputException e) {
                    throw new IOException("zstd decompress failed", e);
                }
            }

            @Override
            public Timeout timeout() {
                return source.timeout();
            }

            @Override
            public void close() throws IOException {
                if (closed) return;
                closed = true;
                super.close();
            }
        };
    }

    public static Sink zstdCompress(Sink sink) {
        return new Sink() {
            private final BufferedSink destination = Okio.buffer(sink);
            private final OutputStream frameOutput = new FilterOutputStream(destination.outputStream()) {
                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    out.write(bytes, offset, length);
                }

                @Override
                public void close() {
                    // 帧结束不关闭底层流；底层流由 Sink.close 持有。
                }
            };
            private ZstdJavaOutputStream encoder;
            private IOException failure;
            private boolean closed;

            private void checkOpen() throws IOException {
                if (closed) throw new IllegalStateException("closed");
                if (failure != null) throw new IOException("zstd stream has failed", failure);
            }

            private ZstdJavaOutputStream encoder() throws IOException {
                if (encoder == null) encoder = new ZstdJavaOutputStream(frameOutput);
                return encoder;
            }

            @Override
            public void write(Buffer source, long byteCount) throws IOException {
                checkOpen();
                try {
                    source.writeTo(encoder(), byteCount);
                    destination.emitCompleteSegments();
                } catch (IOException e) {
                    failure = e;
                    throw e;
                }
            }

            @Override
            public void flush() throws IOException {
                checkOpen();
                try {
                    // flush 输出完整帧；后续写入使用独立的新帧。
                    encoder().close();
                    encoder = null;
                    destination.flush();
                } catch (IOException e) {
                    failure = e;
                    throw e;
                }
            }

            @Override
            public void close() throws IOException {
                if (closed) return;
                closed = true;
                try (BufferedSink ignored = destination) {
                    if (failure != null) throw new IOException("zstd stream has failed", failure);
                    encoder().close();
                }
            }

            @Override
            public Timeout timeout() {
                return sink.timeout();
            }
        };
    }
}
