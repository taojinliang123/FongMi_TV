package com.fongmi.android.tv.impl;

import java.util.Map;

/**
 * 嗅探到的一个视频地址候选：地址与它自己的请求头成对保存
 * （不同候选的 Referer/Cookie 可能不同，切换时必须带各自的头）。
 */
public record ParseCandidate(Map<String, String> headers, String url) {
}
