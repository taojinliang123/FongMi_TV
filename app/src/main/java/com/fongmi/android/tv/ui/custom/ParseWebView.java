package com.fongmi.android.tv.ui.custom;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.DialogInterface;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.impl.ParseCallback;
import com.fongmi.android.tv.impl.ParseCandidate;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.ui.dialog.CloudflareDialog;
import com.fongmi.android.tv.utils.Sniffer;
import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.google.common.net.HttpHeaders;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Request;
import okhttp3.Response;

public final class ParseWebView extends WebView implements DialogInterface.OnDismissListener {

    private static final String TAG = "ParseWebView";

    private static final Pattern PLAYER = Pattern.compile("player.*https?://");
    private static final String BLANK = "about:blank";
    private static final int MAX_URLS = 5;
    // 嗅探命中第一条后，页面再多留一小段时间收集同页的其他视频地址（不阻塞起播）
    private static final long COLLECT_WINDOW_MS = 2000;
    private static final int MAX_CANDIDATES = 20;
    // JS 钩子：fetch/XHR 地址、video 元素 src、performance 资源、blob/MSE 信号
    private static final String HOOK_SCRIPT = "(function(){if(window.__sniffHooked)return;window.__sniffHooked=1;"
            + "var R=/\\.(m3u8|mpd|mp4|mkv|webm|mov|flv|m4a|mp3)(\\?|#|$)/i;"
            + "function rep(u){try{if(u&&R.test(u))SniffBridge.report(new URL(u,location.href).href);}catch(e){}}"
            + "function media(){try{SniffBridge.media();}catch(e){}}"
            + "var of=window.fetch;if(of){window.fetch=function(){var a=arguments[0];rep(typeof a==='string'?a:(a&&a.url));return of.apply(this,arguments);};}"
            + "var oo=XMLHttpRequest.prototype.open;XMLHttpRequest.prototype.open=function(m,u){rep(u);return oo.apply(this,arguments);};"
            + "var oc=URL.createObjectURL;URL.createObjectURL=function(o){var u=oc.call(URL,o);if(o&&o.type&&o.type.indexOf('video')===0)media();return u;};"
            + "if(window.MediaSource){var oa=MediaSource.prototype.addSourceBuffer;MediaSource.prototype.addSourceBuffer=function(){media();return oa.apply(this,arguments);};}"
            + "function scan(){document.querySelectorAll('video,audio,source').forEach(function(v){rep(v.src);rep(v.currentSrc);if(v.src&&v.src.indexOf('blob:')===0)media();if(v.tagName==='VIDEO'&&v.paused){v.muted=true;var pr=v.play();if(pr)pr.catch(function(){});}});"
            + "try{performance.getEntriesByType('resource').forEach(function(e){rep(e.name);});}catch(e){}}"
            + "scan();setInterval(scan,700);})();";

    private final AtomicReference<ParseCallback> callbackRef = new AtomicReference<>();
    private final List<ParseWebView> children = new ArrayList<>();
    private final LinkedHashSet<String> urls = new LinkedHashSet<>();
    private final List<ParseCandidate> candidates = new ArrayList<>();
    private final Runnable timer = this::onTimeout;
    private final Runnable collectTimer = this::finishCollect;
    private ParseCallback collectCallback;
    private boolean collecting;
    // 低分候选（疑似广告/预览）短等窗口：等更好候选，高分立即起播不拖慢普通源
    private static final long GRACE_MS = 1200;
    private static final int SCORE_IMMEDIATE = 40;
    private final Runnable graceTimer = this::flushPending;
    private Map<String, String> pendingHeaders;
    private String pendingUrl;
    private int pendingScore = Integer.MIN_VALUE;
    private boolean graceStarted;
    // 无后缀探活：上限与去重，避免请求风暴
    private static final int MAX_PROBES = 8;
    private final LinkedHashSet<String> probed = new LinkedHashSet<>();
    private volatile boolean mediaSignal;
    private volatile boolean pageFinishedFlag;
    private long startAt;
    private CloudflareDialog dialog;
    private volatile String userAgent;
    private boolean destroyed;
    private boolean stopped;
    private volatile boolean loadFailed;
    private boolean detect;
    private int pageGeneration;
    private String clickScript;
    private String from;
    private String key;
    private String url;

    public static ParseWebView create(@NonNull Context context) {
        return new ParseWebView(context);
    }

    private ParseWebView(@NonNull Context context) {
        super(context);
        initSettings();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void initSettings() {
        WebSettings setting = getSettings();
        setting.setSupportZoom(true);
        setting.setUseWideViewPort(true);
        setting.setDatabaseEnabled(true);
        setting.setDomStorageEnabled(true);
        setting.setJavaScriptEnabled(true);
        setting.setBuiltInZoomControls(true);
        setting.setDisplayZoomControls(false);
        setting.setLoadWithOverviewMode(true);
        setting.setUserAgentString(Setting.getUa());
        userAgent = setting.getUserAgentString();
        setting.setMediaPlaybackRequiresUserGesture(false);
        setting.setJavaScriptCanOpenWindowsAutomatically(false);
        setting.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        addJavascriptInterface(new Bridge(), "SniffBridge");
        setWebViewClient(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? new OreoClient() : new Client());
    }

    public ParseWebView start(String key, String from, Map<String, String> headers, String url, String click, ParseCallback callback, boolean detect) {
        SpiderDebug.log(TAG, "key=%s, from=%s, click=%s, url=%s, headers=%s", key, from, click, url, headers);
        startAt = System.currentTimeMillis();
        mediaSignal = false;
        pageFinishedFlag = false;
        App.post(timer, Constant.TIMEOUT_PARSE_WEB);
        callbackRef.set(callback);
        this.detect = detect;
        this.clickScript = click;
        this.from = from;
        this.key = key;
        this.url = url;
        Map<String, String> safeHeaders = headers == null ? Collections.emptyMap() : headers;
        WebViewClicker.ensureViewport(this);
        setHeaders(safeHeaders, url);
        loadUrl(url, safeHeaders);
        return this;
    }

    private void setHeaders(Map<String, String> headers, String url) {
        CookieManager manager = CookieManager.getInstance();
        manager.setAcceptCookie(true);
        manager.setAcceptThirdPartyCookies(this, true);
        for (Map.Entry<String, String> entry : headers.entrySet()) applyHeader(entry, url);
    }

    private void applyHeader(Map.Entry<String, String> entry, String url) {
        String name = entry.getKey();
        if (HttpHeaders.USER_AGENT.equalsIgnoreCase(UrlUtil.fixHeader(name))) {
            userAgent = entry.getValue();
            getSettings().setUserAgentString(userAgent);
        } else if (HttpHeaders.COOKIE.equalsIgnoreCase(name)) {
            WebViewCookies.set(this, url, entry.getValue());
        }
    }

    private class Client extends WebViewClient {

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            super.onPageStarted(view, url, favicon);
            pageGeneration++;
            view.evaluateJavascript(HOOK_SCRIPT, null);
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            if ((callbackRef.get() == null && !collecting) || loadFailed) return super.shouldInterceptRequest(view, request);
            Uri uri = request.getUrl();
            String url = uri.toString();
            String host = uri.getHost();
            if (isLocalDocument(uri)) return super.shouldInterceptRequest(view, request);
            boolean cloudflare = WebViewCloudflare.isResource(uri);
            if (TextUtils.isEmpty(host) || (!cloudflare && WebViewRules.isAd(uri))) return WebViewRules.empty();
            Map<String, String> headers = request.getRequestHeaders();
            if (WebViewCloudflare.isTurnstile(uri)) App.post(ParseWebView.this::showDialog);
            if (detect && PLAYER.matcher(url).find() && addUrl(url)) {
                onParseAdd(headers, url);
            } else if (isVideoFormat(url) || isMediaSignal(headers)) {
                App.post(() -> {
                    if (!loadFailed) onParseSuccess(headers, url);
                });
            } else {
                probeContentType(headers, url);
            }
            return super.shouldInterceptRequest(view, request);
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            super.onReceivedError(view, request, error);
            if (request.isForMainFrame()) onLoadError("network", error.getErrorCode());
        }

        @Override
        public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse errorResponse) {
            super.onReceivedHttpError(view, request, errorResponse);
            if (WebViewCloudflare.isChallenge(errorResponse)) App.post(ParseWebView.this::showDialog);
            else if (request.isForMainFrame()) onLoadError("HTTP", errorResponse.getStatusCode());
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            if (BLANK.equals(url) || stopped || loadFailed) return;
            pageFinishedFlag = true;
            view.evaluateJavascript(HOOK_SCRIPT, null);
            int generation = pageGeneration;
            BooleanSupplier current = () -> !stopped && !loadFailed && generation == pageGeneration;
            Uri uri = Uri.parse(url);
            evaluateJavascript(WebViewCloudflare.CHECK_SCRIPT, value -> {
                if (!current.getAsBoolean()) return;
                if ("true".equalsIgnoreCase(value)) showDialog();
                else WebViewRules.apply(ParseWebView.this, uri, clickScript, current);
            });
        }

        @Override
        @SuppressLint("WebViewClientOnReceivedSslError")
        public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
            handler.proceed();
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return false;
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private final class OreoClient extends Client {

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            stop(true, true);
            destroyView();
            return true;
        }
    }

    public final class Bridge {

        @JavascriptInterface
        public void report(String url) {
            if (url == null || !url.startsWith("http")) return;
            App.post(() -> {
                if (!stopped && !loadFailed && isVideoFormat(url)) onParseSuccess(Collections.emptyMap(), url);
            });
        }

        @JavascriptInterface
        public void media() {
            mediaSignal = true;
        }
    }

    // 自适应超时：有媒体信号/页面未加载完/低分候选待定时延长，上限 30 秒；成功路径不受影响
    private void onTimeout() {
        if (stopped || collecting || callbackRef.get() == null) return;
        long elapsed = System.currentTimeMillis() - startAt;
        if (elapsed < 30000 && (mediaSignal || !pageFinishedFlag || pendingUrl != null)) {
            SpiderDebug.log(TAG, "timeout extend elapsed=%d media=%s finished=%s", elapsed, mediaSignal, pageFinishedFlag);
            App.post(timer, 5000);
            return;
        }
        stop(true);
    }

    private static boolean isLocalDocument(Uri uri) {
        return "about".equalsIgnoreCase(uri.getScheme()) || "data".equalsIgnoreCase(uri.getScheme());
    }

    private synchronized boolean addUrl(String url) {
        return urls.size() < MAX_URLS && urls.add(url);
    }

    private void showDialog() {
        Activity activity = App.activity();
        if (stopped || callbackRef.get() == null || dialog != null || activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (getParent() != null) ((ViewGroup) getParent()).removeView(this);
        dialog = CloudflareDialog.create(activity, this, this).show();
        App.removeCallbacks(timer);
    }

    private void hideDialog() {
        CloudflareDialog current = dialog;
        dialog = null;
        if (current != null) current.dismiss();
    }

    @Override
    public void onDismiss(DialogInterface dialog) {
        this.dialog = null;
        stop(true);
    }

    // 无后缀直链：浏览器媒体请求自带信号（Sec-Fetch-Dest/Accept），命中即正片
    private static boolean isMediaSignal(Map<String, String> headers) {
        if (headers == null) return false;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String name = e.getKey() == null ? "" : e.getKey().toLowerCase();
            String value = e.getValue() == null ? "" : e.getValue().toLowerCase();
            if (name.equals("sec-fetch-dest") && (value.equals("video") || value.equals("audio"))) return true;
            if (name.equals("accept") && (value.contains("video/") || value.contains("mpegurl") || value.contains("dash+xml"))) return true;
        }
        return false;
    }

    private static boolean isSuspicious(String url) {
        String u = url.toLowerCase();
        String path = u.split("[?#]")[0];
        if (path.endsWith(".html") || path.endsWith(".htm") || path.endsWith(".js") || path.endsWith(".css") || path.endsWith(".json") || path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".gif") || path.endsWith(".svg") || path.endsWith(".ico") || path.endsWith(".woff") || path.endsWith(".woff2") || path.endsWith(".ts")) return false;
        return u.contains("m3u8") || u.contains("/play") || u.contains("stream") || u.contains("/video") || u.contains("/media") || u.contains("/vod") || u.contains("/hls") || u.contains("/dash") || u.contains("/watch") || u.contains("movie") || u.contains("/film");
    }

    // 可疑无后缀地址异步探响应类型，命中才起播；不阻塞页面与普通源
    private void probeContentType(Map<String, String> headers, String url) {
        if (!isSuspicious(url)) return;
        synchronized (probed) {
            if (probed.size() >= MAX_PROBES || !probed.add(url)) return;
        }
        Map<String, String> resultHeaders = getResultHeaders(headers, url);
        Request.Builder builder = new Request.Builder().url(url).head();
        for (Map.Entry<String, String> e : resultHeaders.entrySet()) {
            if (e.getKey() != null && e.getValue() != null && !e.getKey().equalsIgnoreCase("Range")) builder.header(e.getKey(), e.getValue());
        }
        try {
            OkHttp.client(3000).newCall(builder.build()).enqueue(new Callback() {
                @Override
                public void onFailure(@NonNull Call call, @NonNull IOException e) {
                }

                @Override
                public void onResponse(@NonNull Call call, @NonNull Response response) {
                    try (response) {
                        String type = response.header("Content-Type", "").toLowerCase();
                        long length = response.body() == null ? -1 : response.body().contentLength();
                        boolean media = type.startsWith("video/") || type.startsWith("audio/") || type.contains("mpegurl") || type.contains("dash+xml") || (type.contains("octet-stream") && length > 1024 * 1024);
                        if (media && (response.isSuccessful() || response.code() == 206)) {
                            SpiderDebug.log(TAG, "probe hit type=%s %s", type, url);
                            App.post(() -> {
                                if (!stopped && !loadFailed) onParseSuccess(headers, url);
                            });
                        }
                    }
                }
            });
        } catch (Exception ignored) {
        }
    }

    private boolean isVideoFormat(String url) {
        try {
            if (!detect && url.equals(this.url)) return false;
            Spider spider = VodConfig.get().getSite(key).spider();
            if (spider.manualVideoCheck()) return spider.isVideoFormat(url);
            return Sniffer.isVideoFormat(url);
        } catch (Exception ignored) {
            return Sniffer.isVideoFormat(url);
        }
    }

    private void onParseAdd(Map<String, String> headers, String url) {
        if (callbackRef.get() == null) return;
        App.post(() -> startChild(headers, url));
    }

    private void startChild(Map<String, String> headers, String url) {
        if (stopped || loadFailed || callbackRef.get() == null) return;
        ParseWebView child = ParseWebView.create(App.get());
        children.add(child);
        child.start(key, from, headers, url, clickScript, new ParseCallback() {
            @Override
            public void onParseSuccess(Map<String, String> headers, String url, String from) {
                ParseWebView.this.onParseSuccess(headers, url);
            }

            @Override
            public void onParseError() {
                children.remove(child);
                child.release();
                if (loadFailed && children.isEmpty()) stop(true);
            }

            @Override
            public void onParseCandidates(List<ParseCandidate> list, String from) {
                for (ParseCandidate candidate : list) addCandidate(candidate.headers(), candidate.url());
            }
        }, false);
    }

    private void onLoadError(String kind, int code) {
        if (stopped || loadFailed || callbackRef.get() == null) return;
        SpiderDebug.log(TAG, "load error=%s %d", kind, code);
        loadFailed = true;
        stopLoading();
        if (children.isEmpty()) stop(true);
    }

    private void onParseSuccess(Map<String, String> headers, String url) {
        if (callbackRef.get() != null && !collecting) {
            int score = Sniffer.score(url);
            addCandidate(getResultHeaders(headers, url), url);
            if (score < SCORE_IMMEDIATE) {
                if (score > pendingScore) {
                    pendingScore = score;
                    pendingUrl = url;
                    pendingHeaders = headers;
                }
                SpiderDebug.log(TAG, "low score=%d grace wait %s", score, url);
                // 只在第一个低分候选时起算，后续低分不延长等待
                if (!graceStarted) {
                    graceStarted = true;
                    App.post(graceTimer, GRACE_MS);
                }
                return;
            }
            // 高分正片：取消短等，立即起播
            App.removeCallbacks(graceTimer);
            pendingUrl = null;
            pendingHeaders = null;
            pendingScore = Integer.MIN_VALUE;
            graceStarted = false;
        }
        ParseCallback cb = callbackRef.getAndSet(null);
        if (cb == null) {
            // 已起播：收集窗口内的后续命中只进候选列表
            if (collecting) addCandidate(getResultHeaders(headers, url), url);
            return;
        }
        Uri uri = Uri.parse(url);
        SpiderDebug.log(TAG, "success=%s://%s%s", uri.getScheme(), uri.getHost(), uri.getPath());
        Map<String, String> resultHeaders = getResultHeaders(headers, url);
        addCandidate(resultHeaders, url);
        collectCallback = cb;
        collecting = true;
        cb.onParseSuccess(resultHeaders, url, from);
        // 不停页面：开收集窗口，到时 finishCollect 汇总候选并真正停止
        App.removeCallbacks(timer);
        App.post(collectTimer, COLLECT_WINDOW_MS);
    }

    private void flushPending() {
        String url = pendingUrl;
        Map<String, String> headers = pendingHeaders;
        pendingUrl = null;
        pendingHeaders = null;
        pendingScore = Integer.MIN_VALUE;
        graceStarted = false;
        if (url == null || stopped || callbackRef.get() == null) return;
        // 短等到期仍只有低分候选：照常起播（候选列表可切换）
        ParseCallback cb = callbackRef.getAndSet(null);
        if (cb == null) return;
        Map<String, String> resultHeaders = getResultHeaders(headers, url);
        collectCallback = cb;
        collecting = true;
        cb.onParseSuccess(resultHeaders, url, from);
        App.removeCallbacks(timer);
        App.post(collectTimer, COLLECT_WINDOW_MS);
    }

    private void addCandidate(Map<String, String> headers, String url) {
        synchronized (candidates) {
            if (candidates.size() >= MAX_CANDIDATES) return;
            for (ParseCandidate candidate : candidates) if (candidate.url().equals(url)) return;
            candidates.add(new ParseCandidate(new LinkedHashMap<>(headers), url));
        }
    }

    boolean isCollecting() {
        return collecting;
    }

    private void finishCollect() {
        if (!collecting) return;
        // 子页还在收集时稍等一会儿，让子页候选并进来（子页窗口与本页同时起算，有界等待）
        for (ParseWebView child : children) if (child.isCollecting()) {
            App.post(collectTimer, 500);
            return;
        }
        collecting = false;
        ParseCallback cb = collectCallback;
        collectCallback = null;
        List<ParseCandidate> result;
        synchronized (candidates) {
            result = new ArrayList<>(candidates);
        }
        result.sort((a, b) -> Integer.compare(Sniffer.score(b.url()), Sniffer.score(a.url())));
        if (cb != null && !result.isEmpty()) cb.onParseCandidates(result, from);
        stop(false);
    }

    private Map<String, String> getResultHeaders(Map<String, String> headers, String url) {
        Map<String, String> result = new LinkedHashMap<>(headers == null ? Collections.emptyMap() : headers);
        putHeader(result, HttpHeaders.COOKIE, CookieManager.getInstance().getCookie(url));
        putHeader(result, HttpHeaders.USER_AGENT, userAgent);
        return result;
    }

    private static void putHeader(Map<String, String> headers, String name, String value) {
        if (TextUtils.isEmpty(value)) return;
        headers.keySet().removeIf(name::equalsIgnoreCase);
        headers.put(name, value);
    }

    private void stop(boolean error) {
        stop(error, false);
    }

    private void stop(boolean error, boolean rendererGone) {
        if (stopped) return;
        ParseCallback cb = callbackRef.getAndSet(null);
        stopped = true;
        collecting = false;
        collectCallback = null;
        synchronized (candidates) {
            candidates.clear();
        }
        hideDialog();
        if (!rendererGone) {
            stopLoading();
            loadUrl(BLANK);
        }
        App.removeCallbacks(timer);
        App.removeCallbacks(collectTimer);
        App.removeCallbacks(graceTimer);
        pendingUrl = null;
        pendingHeaders = null;
        pendingScore = Integer.MIN_VALUE;
        graceStarted = false;
        for (ParseWebView child : children) child.release();
        children.clear();
        synchronized (this) {
            urls.clear();
        }
        synchronized (probed) {
            probed.clear();
        }
        if (error && cb != null) cb.onParseError();
    }

    public void release() {
        stop(false);
        destroyView();
    }

    private void destroyView() {
        if (destroyed) return;
        destroyed = true;
        destroy();
    }
}
