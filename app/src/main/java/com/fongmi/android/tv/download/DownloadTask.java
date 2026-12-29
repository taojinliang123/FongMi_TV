package com.fongmi.android.tv.download;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

// 一个剧集的下载任务，Gson 序列化后持久化到本地文件
public class DownloadTask {

    public static final int WAITING = 0;
    public static final int RUNNING = 1;
    public static final int PAUSED = 2;
    public static final int DONE = 3;
    public static final int FAILED = 4;

    public String id;
    public String vodName;
    public String episodeName;
    public String url;
    public Map<String, String> headers;
    public String format;
    public String fileName;
    public int status;
    public long totalBytes;
    public long doneBytes;
    public int totalSegs;
    public int doneSegs;
    public long speed;
    public String resultUri;
    public String error;
    public long createdAt;

    public DownloadTask() {
    }

    public static DownloadTask create(String vodName, String episodeName, String url, Map<String, String> headers, String format, String fileName) {
        DownloadTask task = new DownloadTask();
        task.id = UUID.randomUUID().toString();
        task.vodName = vodName;
        task.episodeName = episodeName;
        task.url = url;
        task.headers = headers == null ? new HashMap<>() : new HashMap<>(headers);
        task.format = format;
        task.fileName = fileName;
        task.status = WAITING;
        task.createdAt = System.currentTimeMillis();
        return task;
    }

    public boolean isTorrent() {
        return "torrent".equals(format) || (url != null && url.startsWith("magnet:"));
    }

    public boolean isGopeed() {
        if ("gopeed".equals(format)) return true;
        if (url == null) return false;
        String lower = url.toLowerCase();
        return lower.startsWith("ed2k://") || lower.startsWith("ftp://");
    }

    public boolean isHls() {
        if (format != null && format.toLowerCase().contains("mpegurl")) return true;
        return url != null && url.toLowerCase().contains(".m3u8");
    }

    public String title() {
        return episodeName == null || episodeName.isEmpty() ? vodName : vodName + " - " + episodeName;
    }

    // 0-100；HLS 按分片数、直链按字节数，未知总量时返回 -1
    public int percent() {
        if (status == DONE) return 100;
        if (isHls()) return totalSegs > 0 ? (int) (doneSegs * 100L / totalSegs) : -1;
        return totalBytes > 0 ? (int) (doneBytes * 100L / totalBytes) : -1;
    }
}
