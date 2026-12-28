package com.fongmi.android.tv.player.exo;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 多线程并行下载数据源：把一个 HTTP 资源按区间切块、用多个连接并行下载后按序供给读取方，
 * 用于单连接限速的小站点提速。服务器不支持 Range、资源过小或探测失败时自动回退单连接直读，
 * 行为与普通数据源一致。由设置项 parallel_threads 控制，默认关闭。
 */
@UnstableApi
public final class ParallelDataSource implements DataSource {

    public static final class Factory implements DataSource.Factory {

        private final DataSource.Factory upstream;
        private final int threads;

        public Factory(DataSource.Factory upstream, int threads) {
            this.upstream = upstream;
            this.threads = Math.max(2, threads);
        }

        @Override
        public DataSource createDataSource() {
            return new ParallelDataSource(upstream, threads);
        }
    }

    private static final long MIN_PARALLEL_BYTES = 512 * 1024; // 小于此体积切块收益不够探测开销
    private static final int BLOCK_BYTES = 256 * 1024;
    private static final int MAX_AHEAD_BLOCKS = 8; // 读指针前方最多预取的块数，限制内存占用

    private static final class Block {
        final long start;
        final int length;
        byte[] data;
        int filled;
        IOException error;
        boolean done;

        Block(long start, int length) {
            this.start = start;
            this.length = length;
        }
    }

    private final DataSource.Factory upstreamFactory;
    private final int threads;
    private final List<TransferListener> listeners = new ArrayList<>();
    private final Object lock = new Object();
    private final List<DataSource> activeSources = new ArrayList<>();

    private DataSpec dataSpec;
    private Map<String, List<String>> responseHeaders = new HashMap<>();
    private DataSource single;
    private boolean parallel;
    private Block[] blocks;
    private int readBlock;
    private int readOffset;
    private long rangeLength;
    private ExecutorService executor;
    private AtomicInteger claim;
    private volatile boolean closed;

    private ParallelDataSource(DataSource.Factory upstreamFactory, int threads) {
        this.upstreamFactory = upstreamFactory;
        this.threads = threads;
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        listeners.add(transferListener);
        // 后加的 listener 也走 guard，否则空 DataSpec 崩溃路径还在
        if (single != null) single.addTransferListener(guard(transferListener));
    }

    @Override
    public long open(DataSpec spec) throws IOException {
        // 复用实例时先重置上一轮状态，避免 parallel/blocks/executor 残留串扰
        resetState();
        dataSpec = spec;
        closed = false;
        readBlock = 0;
        readOffset = 0;
        Uri uri = spec.uri;
        String scheme = uri.getScheme();
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase();
        // 磁力/torrent 解析出的是 127.0.0.1 本地流，多线程分块拉同一本地地址没意义还抢分片窗口，自动单线程
        String host = uri.getHost();
        boolean localStream = "127.0.0.1".equals(host) || "localhost".equals(host) || "::1".equals(host);
        if (localStream || scheme == null || !(scheme.equals("http") || scheme.equals("https")) || path.endsWith(".m3u8") || path.endsWith(".mpd")) {
            return openSingle(spec);
        }
        DataSource head = newUpstream();
        long remaining;
        try {
            remaining = head.open(spec);
        } catch (IOException e) {
            closeQuietly(head);
            throw e;
        }
        responseHeaders = head.getResponseHeaders();
        // 长度未知（chunked）或太小：直接用这条连接单线程读
        if (remaining == C.LENGTH_UNSET || remaining < MIN_PARALLEL_BYTES) {
            single = head;
            return remaining;
        }
        long rangeEnd = spec.position + remaining;
        boolean rangeOk = false;
        DataSource probe = newUpstream();
        try {
            rangeOk = probe.open(spec.buildUpon().setPosition(rangeEnd - 1).setLength(1).build()) == 1;
        } catch (IOException ignored) {
        }
        closeQuietly(probe);
        if (!rangeOk) {
            single = head;
            return remaining;
        }
        closeQuietly(head);
        rangeLength = remaining;
        int count = (int) ((remaining + BLOCK_BYTES - 1) / BLOCK_BYTES);
        if (count < 2) return openSingle(spec);
        blocks = new Block[count];
        for (int i = 0; i < count; i++) {
            long start = spec.position + (long) i * BLOCK_BYTES;
            blocks[i] = new Block(start, (int) Math.min(BLOCK_BYTES, rangeEnd - start));
        }
        claim = new AtomicInteger();
        parallel = true;
        executor = Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "parallel-ds");
            thread.setDaemon(true);
            return thread;
        });
        for (int i = 0; i < threads; i++) executor.execute(this::runWorker);
        return remaining;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (!parallel) {
            DataSource source = single;
            if (source == null) throw new IOException("ParallelDataSource closed");
            return source.read(buffer, offset, length);
        }
        Block[] blocks = this.blocks;
        if (blocks == null) throw new IOException("ParallelDataSource closed");
        Block block;
        synchronized (lock) {
            while (true) {
                if (closed) throw new IOException("ParallelDataSource closed");
                if (readBlock >= blocks.length) return C.RESULT_END_OF_INPUT;
                block = blocks[readBlock];
                if (block.done) break;
                try {
                    lock.wait(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
            }
            if (block.data == null) throw block.error != null ? block.error : new IOException("block download failed");
        }
        int available = block.filled - readOffset;
        if (available <= 0) return C.RESULT_END_OF_INPUT;
        int copy = Math.min(length, available);
        System.arraycopy(block.data, readOffset, buffer, offset, copy);
        readOffset += copy;
        if (readOffset >= block.filled) {
            readBlock++;
            readOffset = 0;
            synchronized (lock) {
                lock.notifyAll();
            }
        }
        return copy;
    }

    @Nullable
    @Override
    public Uri getUri() {
        if (single != null) return single.getUri();
        return dataSpec != null ? dataSpec.uri : null;
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        if (single != null) return single.getResponseHeaders();
        return responseHeaders;
    }

    @Override
    public void close() throws IOException {
        closed = true;
        synchronized (lock) {
            lock.notifyAll();
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        synchronized (activeSources) {
            for (DataSource source : new ArrayList<>(activeSources)) closeQuietly(source);
            activeSources.clear();
        }
        if (single != null) {
            single.close();
            single = null;
        }
        parallel = false;
        blocks = null;
    }

    private void resetState() {
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        synchronized (activeSources) {
            for (DataSource source : new ArrayList<>(activeSources)) closeQuietly(source);
            activeSources.clear();
        }
        if (single != null) {
            closeQuietly(single);
            single = null;
        }
        parallel = false;
        blocks = null;
        claim = null;
        rangeLength = 0;
        responseHeaders = new HashMap<>();
    }

    private long openSingle(DataSpec spec) throws IOException {
        single = newUpstream();
        return single.open(spec);
    }

    private DataSource newUpstream() {
        DataSource source = upstreamFactory.createDataSource();
        for (TransferListener listener : listeners) source.addTransferListener(guard(listener));
        return source;
    }

    private TransferListener guard(TransferListener listener) {
        return new TransferListener() {
            @Override
            public void onTransferInitializing(DataSource source, DataSpec dataSpec, boolean isNetwork) {
                if (dataSpec == null) return;
                synchronized (listener) {
                    listener.onTransferInitializing(source, dataSpec, isNetwork);
                }
            }

            @Override
            public void onTransferStart(DataSource source, DataSpec dataSpec, boolean isNetwork) {
                if (dataSpec == null) return;
                synchronized (listener) {
                    listener.onTransferStart(source, dataSpec, isNetwork);
                }
            }

            @Override
            public void onBytesTransferred(DataSource source, DataSpec dataSpec, boolean isNetwork, int bytesTransferred) {
                if (dataSpec == null) return;
                synchronized (listener) {
                    listener.onBytesTransferred(source, dataSpec, isNetwork, bytesTransferred);
                }
            }

            @Override
            public void onTransferEnd(DataSource source, DataSpec dataSpec, boolean isNetwork) {
                if (dataSpec == null) return;
                synchronized (listener) {
                    listener.onTransferEnd(source, dataSpec, isNetwork);
                }
            }
        };
    }

    private void runWorker() {
        Block[] blocks = this.blocks;
        AtomicInteger claim = this.claim;
        if (blocks == null || claim == null) return;
        while (!closed) {
            int index;
            synchronized (lock) {
                while (!closed && claim.get() >= Math.min(blocks.length, readBlock + MAX_AHEAD_BLOCKS)) {
                    try {
                        lock.wait(100);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (closed) return;
                index = claim.getAndIncrement();
                if (index >= blocks.length) return;
            }
            fillBlock(blocks[index]);
            synchronized (lock) {
                lock.notifyAll();
            }
        }
    }

    private void fillBlock(Block block) {
        for (int attempt = 0; attempt < 2 && !closed; attempt++) {
            DataSource source = newUpstream();
            synchronized (activeSources) {
                activeSources.add(source);
            }
            try {
                source.open(dataSpec.buildUpon().setPosition(block.start).setLength(block.length).build());
                byte[] data = new byte[block.length];
                int filled = 0;
                while (filled < block.length) {
                    int read = source.read(data, filled, block.length - filled);
                    if (read == C.RESULT_END_OF_INPUT) break;
                    filled += read;
                }
                synchronized (lock) {
                    if (filled == block.length) {
                        block.data = data;
                        block.filled = filled;
                        block.error = null;
                    } else {
                        block.error = new IOException("unexpected end of stream");
                    }
                    block.done = true;
                }
                return;
            } catch (IOException | RuntimeException e) {
                synchronized (lock) {
                    block.error = e instanceof IOException ? (IOException) e : new IOException(e);
                }
            } finally {
                closeQuietly(source);
                synchronized (activeSources) {
                    activeSources.remove(source);
                }
            }
        }
        synchronized (lock) {
            block.done = true;
        }
    }

    private void closeQuietly(DataSource source) {
        try {
            source.close();
        } catch (IOException ignored) {
        }
    }
}
