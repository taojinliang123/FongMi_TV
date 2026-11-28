package com.fongmi.android.tv.player;

import android.util.Xml;

import com.fongmi.android.tv.setting.DanmakuOptions;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;

import master.flame.danmaku.danmaku.model.BaseDanmaku;
import master.flame.danmaku.danmaku.model.IDanmakus;
import master.flame.danmaku.danmaku.model.android.Danmakus;
import master.flame.danmaku.danmaku.parser.BaseDanmakuParser;

/**
 * DanmakuFlameMaster 解析器：数据源为已解析的 DanmakuItem 列表（点播弹幕）。
 * 内容格式识别（parseContent）：bilibili 风格 XML（&lt;d p="..."&gt;）或常见 JSON 数组/对象。
 * 按 DanmakuOptions 的显示开关过滤类型；渐变色（colors）在 DanmakuFlameMaster 无对应能力，忽略。
 */
public final class FlameDanmakuParser extends BaseDanmakuParser {

    private final List<DanmakuItem> items;
    private final DanmakuOptions options;

    public FlameDanmakuParser(List<DanmakuItem> items, DanmakuOptions options) {
        this.items = items;
        this.options = options;
    }

    @Override
    public IDanmakus parse() {
        Danmakus danmakus = new Danmakus();
        float density = getDisplayer() == null ? 1.0f : getDisplayer().getDensity();
        int index = 0;
        for (DanmakuItem item : items) {
            if (!isVisible(item.type())) continue;
            BaseDanmaku danmaku = mContext.mDanmakuFactory.createDanmaku(item.type(), mContext);
            if (danmaku == null || danmaku.duration == null) continue;
            danmaku.text = item.text();
            danmaku.setTime(Math.max(0, item.time() + options.timeOffsetMs));
            danmaku.textSize = (item.size() > 0 ? item.size() : 25f) * Math.max(0.1f, density - 0.6f);
            danmaku.textColor = item.color();
            danmaku.index = index++;
            danmaku.priority = 0;
            danmaku.setTimer(mTimer);
            danmakus.addItem(danmaku);
        }
        return danmakus;
    }

    private boolean isVisible(int type) {
        return switch (type) {
            case DanmakuItem.TYPE_SCROLL -> options.showScroll;
            case DanmakuItem.TYPE_BOTTOM -> options.showBottom;
            case DanmakuItem.TYPE_TOP -> options.showTop;
            case DanmakuItem.TYPE_REVERSE -> options.showReverse;
            default -> true;
        };
    }

    public static List<DanmakuItem> parseContent(String content) {
        if (content == null) return List.of();
        String text = content.trim();
        if (text.isEmpty()) return List.of();
        try {
            if (text.contains("<d ") || text.startsWith("<?xml") || text.startsWith("<i>")) return parseXml(text);
            return parseJson(text);
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<DanmakuItem> parseXml(String text) throws Exception {
        List<DanmakuItem> items = new ArrayList<>();
        XmlPullParser parser = Xml.newPullParser();
        parser.setInput(new StringReader(text));
        int event = parser.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && "d".equals(parser.getName())) {
                String p = parser.getAttributeValue(null, "p");
                String value = parser.nextText();
                if (p != null && value != null && !value.isBlank()) {
                    String[] parts = p.split(",");
                    try {
                        long time = (long) (Double.parseDouble(parts[0]) * 1000);
                        int type = parts.length > 1 ? mapXmlType(Integer.parseInt(parts[1].trim())) : DanmakuItem.TYPE_SCROLL;
                        float size = parts.length > 2 ? Float.parseFloat(parts[2].trim()) : 0;
                        int color = parts.length > 3 ? 0xff000000 | (Integer.parseInt(parts[3].trim()) & 0xffffff) : 0xffffffff;
                        items.add(new DanmakuItem(value, time, type, color, size, null));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            event = parser.next();
        }
        return items;
    }

    private static int mapXmlType(int type) {
        return switch (type) {
            case 4 -> DanmakuItem.TYPE_BOTTOM;
            case 5 -> DanmakuItem.TYPE_TOP;
            case 6 -> DanmakuItem.TYPE_REVERSE;
            default -> DanmakuItem.TYPE_SCROLL;
        };
    }

    private static List<DanmakuItem> parseJson(String text) throws Exception {
        List<DanmakuItem> items = new ArrayList<>();
        JSONArray array = null;
        if (text.startsWith("[")) {
            array = new JSONArray(text);
        } else {
            JSONObject root = new JSONObject(text);
            for (String key : new String[]{"danmuku", "danmaku", "data", "result", "comments"}) {
                if (root.opt(key) instanceof JSONArray found) {
                    array = found;
                    break;
                }
            }
        }
        if (array == null) return items;
        for (int i = 0; i < array.length(); i++) {
            Object element = array.opt(i);
            DanmakuItem item = element instanceof JSONObject object ? fromObject(object) : element instanceof JSONArray row ? fromRow(row) : null;
            if (item != null) items.add(item);
        }
        return items;
    }

    private static DanmakuItem fromObject(JSONObject object) {
        String text = object.optString("text", object.optString("content", ""));
        if (text.isBlank()) return null;
        double timeValue = object.optDouble("time", Double.NaN);
        long time = Double.isNaN(timeValue) ? 0 : timeValue > 100_000 ? (long) timeValue : (long) (timeValue * 1000);
        int type = mapXmlType(object.optInt("type", DanmakuItem.TYPE_SCROLL));
        int rawColor = object.optInt("color", 0xffffff);
        int color = 0xff000000 | (rawColor & 0xffffff);
        float size = (float) object.optDouble("size", 0);
        return new DanmakuItem(text, time, type, color, size, null);
    }

    private static DanmakuItem fromRow(JSONArray row) {
        // 常见数组格式：[时间(秒), 类型, 颜色, 作者, 文本, ...]
        if (row.length() < 5) return null;
        String text = row.optString(4, "");
        if (text.isBlank()) return null;
        long time = (long) (row.optDouble(0, 0) * 1000);
        int type = mapXmlType(row.optInt(1, DanmakuItem.TYPE_SCROLL));
        int color = 0xff000000 | (row.optInt(2, 0xffffff) & 0xffffff);
        return new DanmakuItem(text, time, type, color, 0, null);
    }
}
