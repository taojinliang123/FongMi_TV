package com.fongmi.android.tv.bean;

import android.text.TextUtils;

import com.fongmi.android.tv.player.track.TrackUtil;
import com.fongmi.android.tv.utils.SubtitleArchive;
import com.github.catvod.utils.UriUtil;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public final class SubtitleSearchItem {

    public static final int SOURCE_ASSRT = 0;
    public static final int SOURCE_SUBHD = 1;
    public static final int SOURCE_ZIMUKU = 2;
    public static final int SOURCE_OPENSUBTITLES = 3;
    public static final int SOURCE_LOCAL = 4;
    public static final int SOURCE_XUNLEI = 5;

    private final int id;
    private final int source;
    private final String ref;
    private final String name;
    private final String url;
    private final String lang;

    private SubtitleSearchItem(int id, int source, String ref, String name, String url, String lang) {
        this.id = id;
        this.source = source;
        this.ref = ref;
        this.name = name;
        this.url = url;
        this.lang = lang;
    }

    public static SubtitleSearchItem from(int id, String name, String url, String lang) {
        return new SubtitleSearchItem(id, SOURCE_ASSRT, String.valueOf(id), name, url, lang);
    }

    public static SubtitleSearchItem fromSource(int source, String ref, String name, String url, String lang) {
        return new SubtitleSearchItem(0, source, ref, name, url, lang);
    }

    public static List<SubtitleSearchItem> fromFiles(List<File> files, String lang) {
        List<SubtitleSearchItem> items = new ArrayList<>();
        for (File file : files) items.add(new SubtitleSearchItem(0, SOURCE_LOCAL, "", file.getName(), file.getAbsolutePath(), lang));
        return items;
    }

    public SubtitleSearchItem withUrl(String url) {
        return new SubtitleSearchItem(id, source, ref, name, url, lang);
    }

    public SubtitleSearchItem withNameUrl(String name, String url) {
        return new SubtitleSearchItem(id, source, ref, name, url, lang);
    }

    public int getId() {
        return id;
    }

    public int getSource() {
        return source;
    }

    public String getRef() {
        return TextUtils.isEmpty(ref) ? "" : ref;
    }

    public String getName() {
        return TextUtils.isEmpty(name) ? String.valueOf(id) : name;
    }

    public String getUrl() {
        return TextUtils.isEmpty(url) ? "" : url;
    }

    public String getLang() {
        return TextUtils.isEmpty(lang) ? "" : lang;
    }

    public String getSourceLabel() {
        return switch (source) {
            case SOURCE_XUNLEI -> "迅雷";
            case SOURCE_SUBHD -> "SubHD";
            case SOURCE_ZIMUKU -> "字幕库";
            case SOURCE_OPENSUBTITLES -> "OpenSubtitles";
            case SOURCE_LOCAL -> "";
            default -> "ASSRT";
        };
    }

    public String getText() {
        StringBuilder builder = new StringBuilder(getName());
        if (!TextUtils.isEmpty(getLang())) builder.append(" - ").append(getLang());
        if (!getSourceLabel().isEmpty()) builder.append(" - ").append(getSourceLabel());
        return builder.toString();
    }

    public boolean hasUrl() {
        return !getUrl().isEmpty();
    }

    public boolean isZip() {
        return SubtitleArchive.isZip(getName(), getUrl());
    }

    public boolean isRemote() {
        String scheme = UriUtil.scheme(getUrl());
        return scheme.equals("http") || scheme.equals("https");
    }

    public Sub toSub() {
        return Sub.from(getName(), getUrl(), getLang(), TrackUtil.getSubtitleMimeType(getUrl()));
    }
}
