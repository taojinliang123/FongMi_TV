package com.fongmi.android.tv.ui.custom;

import android.net.Uri;
import android.text.TextUtils;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import com.fongmi.android.tv.api.config.RuleConfig;
import com.fongmi.android.tv.utils.Sniffer;
import com.github.catvod.utils.Util;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

final class WebViewRules {

    static void apply(WebView view, Uri uri, String script, BooleanSupplier current) {
        List<String> scripts = new ArrayList<>(Sniffer.getScript(uri));
        if (!TextUtils.isEmpty(script) && !scripts.contains(script)) scripts.add(0, script);
        evaluate(view, scripts, 0, current, () -> WebViewClicker.click(view, Sniffer.getClick(uri), current));
    }

    // 内置广告域名/路径（配置 ads 之外追加）；只拦子资源，嗅探命中前先过滤
    private static final String[] AD_HOSTS = {"doubleclick.net", "googlesyndication.com", "googleadservices.com", "adnxs.com", "criteo.", "taboola.com", "outbrain.com", "popads.", "propellerads.", "exoclick.com", "trafficjunky.", "adskeeper.", "mgid.com", "revcontent.com", "juicyads.", "adservice.", "adsystem."};
    private static final String[] AD_PATHS = {"/adserver/", "/popunder", "/preroll/", "/advertisement/"};

    static boolean isAd(Uri uri) {
        String host = uri.getHost();
        if (TextUtils.isEmpty(host)) return false;
        String h = host.toLowerCase();
        for (String ad : AD_HOSTS) if (h.contains(ad)) return true;
        if (h.startsWith("ads.") || h.startsWith("ad.") || h.contains(".ads.") || h.contains(".ad.")) return true;
        String path = uri.getPath();
        if (path != null) for (String ad : AD_PATHS) if (path.toLowerCase().contains(ad)) return true;
        return RuleConfig.get().getAds().stream().anyMatch(ad -> Util.containOrMatch(host, ad));
    }

    static WebResourceResponse empty() {
        return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
    }

    private static void evaluate(WebView view, List<String> scripts, int index, BooleanSupplier current, Runnable complete) {
        if (!current.getAsBoolean()) return;
        if (index >= scripts.size()) {
            complete.run();
            return;
        }
        String script = scripts.get(index);
        if (TextUtils.isEmpty(script)) evaluate(view, scripts, index + 1, current, complete);
        else view.evaluateJavascript(script, value -> evaluate(view, scripts, index + 1, current, complete));
    }

    private WebViewRules() {
    }
}
