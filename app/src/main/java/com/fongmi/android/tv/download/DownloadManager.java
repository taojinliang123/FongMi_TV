package com.fongmi.android.tv.download;

import android.os.CancellationSignal;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.player.extractor.Gopeed;
import com.fongmi.android.tv.player.extractor.Torrent;
import com.github.catvod.net.Download;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import okhttp3.Request;

// 下载任务队列：单任务串行执行（HLS 内部 4 线程并发分片），状态持久化，支持暂停/继续/删除/重试
public final class DownloadManager {

    public interface Listener {
        void onChanged();
    }

    private static DownloadManager instance;

    public static synchronized DownloadManager get() {
        if (instance == null) instance = new DownloadManager();
        return instance;
    }

    private static class Control {
        volatile boolean pause;
        volatile boolean removed;
        final CancellationSignal signal = new CancellationSignal();
        volatile Download download;
    }

    private final List<DownloadTask> tasks = new ArrayList<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, Control> controls = new ConcurrentHashMap<>();
    private Thread worker;
    private long lastNotify;

    private DownloadManager() {
        tasks.addAll(DownloadStore.load());
        // 上次进程退出时仍在下载的任务视为已暂停（分片与 .part 都在，可续传）
        boolean changed = false;
        for (DownloadTask task : tasks) {
            if (task.status == DownloadTask.RUNNING) {
                task.status = DownloadTask.PAUSED;
                task.speed = 0;
                changed = true;
            }
        }
        if (changed) DownloadStore.save(tasks);
    }

    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    public synchronized List<DownloadTask> tasks() {
        return new ArrayList<>(tasks);
    }

    public synchronized DownloadTask find(String id) {
        for (DownloadTask task : tasks) if (task.id.equals(id)) return task;
        return null;
    }

    public synchronized boolean enqueue(DownloadTask task) {
        for (DownloadTask existing : tasks) {
            if (existing.url.equals(task.url) && existing.fileName.equals(task.fileName) && existing.status != DownloadTask.FAILED) return false;
        }
        tasks.add(0, task);
        DownloadStore.save(tasks);
        notifyChanged();
        ensureWorker();
        return true;
    }

    public void pause(String id) {
        DownloadTask task = find(id);
        if (task == null) return;
        Control control = controls.get(id);
        if (control != null) {
            control.pause = true;
            if (control.download != null) control.download.pause();
        } else if (task.status == DownloadTask.WAITING) {
            synchronized (this) {
                task.status = DownloadTask.PAUSED;
                DownloadStore.save(tasks);
            }
            notifyChanged();
        }
    }

    public void resume(String id) {
        DownloadTask task = find(id);
        if (task == null) return;
        if (task.status != DownloadTask.PAUSED && task.status != DownloadTask.FAILED) return;
        synchronized (this) {
            task.status = DownloadTask.WAITING;
            task.error = null;
            DownloadStore.save(tasks);
        }
        notifyChanged();
        ensureWorker();
    }

    public void remove(String id, boolean deleteFile) {
        DownloadTask task;
        synchronized (this) {
            task = find(id);
            if (task == null) return;
            tasks.remove(task);
            DownloadStore.save(tasks);
        }
        Control control = controls.get(id);
        if (control != null) {
            control.removed = true;
            control.signal.cancel();
        }
        if (deleteFile && task.resultUri != null) DownloadStorage.deleteResult(task.resultUri);
        DownloadStorage.deleteWorkDir(id);
        notifyChanged();
    }

    public boolean hasActiveWork() {
        synchronized (this) {
            for (DownloadTask task : tasks) if (task.status == DownloadTask.RUNNING || task.status == DownloadTask.WAITING) return true;
        }
        return false;
    }

    public DownloadTask currentRunning() {
        synchronized (this) {
            for (DownloadTask task : tasks) if (task.status == DownloadTask.RUNNING) return task;
        }
        return null;
    }

    private synchronized void ensureWorker() {
        if (worker != null && worker.isAlive()) return;
        worker = new Thread(this::loop, "vod-download");
        worker.start();
    }

    private void loop() {
        while (true) {
            DownloadTask next = null;
            synchronized (this) {
                for (DownloadTask task : tasks) {
                    if (task.status == DownloadTask.WAITING) {
                        next = task;
                        break;
                    }
                }
                if (next == null) {
                    worker = null;
                    return;
                }
                next.status = DownloadTask.RUNNING;
                DownloadStore.save(tasks);
            }
            notifyChanged();
            run(next);
        }
    }

    private void run(DownloadTask task) {
        Control control = new Control();
        controls.put(task.id, control);
        DownloadService.start(App.get());
        try {
            File workDir = DownloadStorage.workDir(task.id);
            File output;
            if (task.isGopeed()) {
                output = Gopeed.downloadWhole(task.url, workDir, new Torrent.DownloadCallback() {
                    @Override
                    public void onProgress(long totalBytes, long doneBytes, long speed) {
                        task.totalBytes = totalBytes;
                        task.doneBytes = doneBytes;
                        task.speed = speed;
                        notifyProgress();
                    }

                    @Override
                    public boolean isCanceled() {
                        return control.pause || control.removed;
                    }
                });
                // 整片下载的真实文件名以种子/资源内文件为准
                task.fileName = output.getName();
            } else if (task.isTorrent()) {
                output = Torrent.downloadWhole(task.url, workDir, new Torrent.DownloadCallback() {
                    @Override
                    public void onProgress(long totalBytes, long doneBytes, long speed) {
                        task.totalBytes = totalBytes;
                        task.doneBytes = doneBytes;
                        task.speed = speed;
                        notifyProgress();
                    }

                    @Override
                    public boolean isCanceled() {
                        return control.pause || control.removed;
                    }
                });
                // 整片下载的真实文件名以种子内文件为准
                task.fileName = output.getName();
            } else if (task.isHls()) {
                long[] last = {System.currentTimeMillis(), 0};
                output = HlsDownloader.download(task.url, task.headers, workDir, new HlsDownloader.Callback() {
                    @Override
                    public void onProgress(long doneBytes, int doneSegs, int totalSegs) {
                        task.doneBytes = doneBytes;
                        task.doneSegs = doneSegs;
                        task.totalSegs = totalSegs;
                        long now = System.currentTimeMillis();
                        if (now - last[0] >= 1000) {
                            task.speed = (doneBytes - last[1]) * 1000 / Math.max(1, now - last[0]);
                            last[0] = now;
                            last[1] = doneBytes;
                        }
                        notifyProgress();
                    }

                    @Override
                    public boolean isCanceled() {
                        return control.pause || control.removed;
                    }
                });
            } else {
                Request.Builder builder = new Request.Builder().url(task.url);
                for (Map.Entry<String, String> entry : task.headers.entrySet()) {
                    try {
                        builder.addHeader(entry.getKey(), entry.getValue());
                    } catch (Exception ignored) {
                    }
                }
                File target = new File(workDir, task.fileName);
                Download download = new Download(builder.build(), target).threads(4).resume(true);
                control.download = download;
                output = download.get(control.signal, (total, bytes, percent) -> {
                    task.totalBytes = total;
                    task.doneBytes = bytes;
                    task.speed = download.getSpeed();
                    notifyProgress();
                });
            }
            if (control.removed) return;
            task.resultUri = DownloadStorage.commit(output, task.fileName);
            synchronized (this) {
                task.status = DownloadTask.DONE;
                task.speed = 0;
                if (task.totalBytes <= 0) task.totalBytes = task.doneBytes;
                DownloadStore.save(tasks);
            }
            DownloadStorage.deleteWorkDir(task.id);
        } catch (Exception e) {
            if (control.removed) return;
            synchronized (this) {
                if (control.pause) {
                    task.status = DownloadTask.PAUSED;
                } else {
                    task.status = DownloadTask.FAILED;
                    task.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                }
                task.speed = 0;
                DownloadStore.save(tasks);
            }
        } finally {
            controls.remove(task.id);
            notifyChanged();
            DownloadService.refresh(App.get());
        }
    }

    private void notifyProgress() {
        long now = System.currentTimeMillis();
        if (now - lastNotify < 400) return;
        lastNotify = now;
        notifyChanged();
        DownloadService.refresh(App.get());
    }

    private void notifyChanged() {
        for (Listener listener : listeners) listener.onChanged();
    }
}
