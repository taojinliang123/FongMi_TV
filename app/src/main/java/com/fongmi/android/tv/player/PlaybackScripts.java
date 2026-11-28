package com.fongmi.android.tv.player;

import android.net.Uri;
import android.text.TextUtils;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.utils.FileUtil;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Prefers;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * 播放页自定义按钮存储（原实现随 mpv 包删除后按使用面重建）。
 * mpv 引擎摘除后，所有按钮都是 Exo 命令按钮（见 ExoCommand）；
 * automatic（启动脚本）类按钮在 Exo 模式下不会被展示，仅保留数据兼容。
 * 持久化仍用 Prefers 的 "mpv_scripts" 键 + org.json 数组，尽量延续旧数据。
 */
public final class PlaybackScripts {

    public static final String PREFERENCE_KEY = "mpv_scripts";
    public static final int MAX_TITLE_LENGTH = 50;
    public static final int MAX_COMMAND_LENGTH = 500;

    private PlaybackScripts() {
    }

    public static List<Item> read() throws JSONException {
        String text = Prefers.getString(PREFERENCE_KEY, "");
        List<Item> items = new ArrayList<>();
        if (TextUtils.isEmpty(text)) return items;
        JSONArray array = new JSONArray(text);
        for (int i = 0; i < array.length(); i++) {
            JSONObject object = array.optJSONObject(i);
            if (object == null) continue;
            Item item = new Item();
            item.id = object.optString("id", UUID.randomUUID().toString());
            item.title = object.optString("title", "");
            item.command = object.optString("command", "");
            item.enabled = object.optBoolean("enabled", true);
            item.hidden = object.optBoolean("hidden", false);
            item.automatic = object.optBoolean("automatic", false);
            items.add(item);
        }
        return items;
    }

    private static void write(List<Item> items) throws JSONException {
        JSONArray array = new JSONArray();
        for (Item item : items) {
            JSONObject object = new JSONObject();
            object.put("id", item.id);
            object.put("title", item.title);
            object.put("command", item.command);
            object.put("enabled", item.enabled);
            object.put("hidden", item.hidden);
            object.put("automatic", item.automatic);
            array.put(object);
        }
        Prefers.put(PREFERENCE_KEY, array.toString());
    }

    public static Item addCommand(String title, String command) throws JSONException {
        List<Item> items = read();
        Item item = new Item();
        item.id = UUID.randomUUID().toString();
        item.title = title;
        item.command = command;
        items.add(item);
        write(items);
        return item;
    }

    public static void updateCommand(String id, String title, String command) throws JSONException {
        List<Item> items = read();
        for (Item item : items) if (item.id.equals(id)) {
            item.title = title;
            item.command = command;
        }
        write(items);
    }

    public static void rename(String id, String title) throws JSONException {
        List<Item> items = read();
        for (Item item : items) if (item.id.equals(id)) item.title = title;
        write(items);
    }

    public static void delete(String id) throws JSONException {
        List<Item> items = read();
        items.removeIf(item -> item.id.equals(id));
        write(items);
    }

    public static void setHidden(String id, boolean hidden) throws JSONException {
        List<Item> items = read();
        for (Item item : items) if (item.id.equals(id)) item.hidden = hidden;
        write(items);
    }

    public static void setEnabled(String id, boolean enabled) throws JSONException {
        List<Item> items = read();
        for (Item item : items) if (item.id.equals(id)) item.enabled = enabled;
        write(items);
    }

    public static void move(String id, String otherId) throws JSONException {
        List<Item> items = read();
        int first = -1, second = -1;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).id.equals(id)) first = i;
            if (items.get(i).id.equals(otherId)) second = i;
        }
        if (first < 0 || second < 0 || first == second) return;
        Collections.swap(items, first, second);
        write(items);
    }

    /**
     * 导入：读取所选文件内容作为一条命令按钮（原 mpv 的 lua 脚本导入已随引擎摘除）。
     * target 非空时替换该按钮，否则新增；automatic 沿用导入入口的页签语义。
     */
    public static Item importFrom(Uri uri, boolean automatic, @Nullable String target) throws IOException, JSONException {
        String content;
        try (var input = Path.open(uri, "Unable to open script file")) {
            content = new String(input.readAllBytes(), StandardCharsets.UTF_8).trim();
        }
        if (content.length() > MAX_COMMAND_LENGTH) content = content.substring(0, MAX_COMMAND_LENGTH);
        List<Item> items = read();
        Item item = null;
        if (target != null) for (Item existing : items) if (existing.id.equals(target)) item = existing;
        if (item == null) {
            item = new Item();
            item.id = UUID.randomUUID().toString();
            items.add(item);
        }
        item.title = FileUtil.getDisplayName(uri, "command");
        item.command = content;
        item.automatic = automatic;
        write(items);
        return item;
    }

    public static final class Item {

        public String id = "";
        public String title = "";
        public String command = "";
        public boolean enabled = true;
        public boolean hidden = false;
        public boolean automatic = false;

        public boolean isCommand() {
            return !TextUtils.isEmpty(command);
        }
    }
}
