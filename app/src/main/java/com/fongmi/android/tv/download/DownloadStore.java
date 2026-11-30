package com.fongmi.android.tv.download;

import com.fongmi.android.tv.App;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.Reader;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;

// 任务列表持久化：files/download_tasks.json
public final class DownloadStore {

    private static final Gson GSON = new Gson();

    private DownloadStore() {
    }

    private static File file() {
        return new File(App.get().getFilesDir(), "download_tasks.json");
    }

    public static synchronized List<DownloadTask> load() {
        File file = file();
        if (!file.exists()) return new ArrayList<>();
        try (Reader reader = new FileReader(file)) {
            List<DownloadTask> tasks = GSON.fromJson(reader, new TypeToken<List<DownloadTask>>() {}.getType());
            return tasks == null ? new ArrayList<>() : tasks;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public static synchronized void save(List<DownloadTask> tasks) {
        File file = file();
        try (Writer writer = new FileWriter(file)) {
            GSON.toJson(tasks, writer);
        } catch (Exception ignored) {
        }
    }
}
