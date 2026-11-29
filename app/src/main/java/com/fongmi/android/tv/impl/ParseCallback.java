package com.fongmi.android.tv.impl;

import java.util.List;
import java.util.Map;

public interface ParseCallback {

    void onParseSuccess(Map<String, String> headers, String url, String from);

    void onParseError();

    /**
     * 嗅探成功后的收集窗口结束时回调：同一页面嗅探到的全部视频地址
     * （含已起播的第一条，顺序为命中顺序）。默认忽略，不影响既有实现。
     */
    default void onParseCandidates(List<ParseCandidate> candidates, String from) {
    }
}
