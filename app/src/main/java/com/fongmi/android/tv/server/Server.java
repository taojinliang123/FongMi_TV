package com.fongmi.android.tv.server;

import com.fongmi.android.tv.service.PlaybackService;
import com.github.catvod.Proxy;
import com.github.catvod.utils.Task;
import com.github.catvod.utils.Util;

public class Server {

    private volatile PlaybackService service;
    private volatile Nano nano;
    private int keepAlive;
    private boolean stopDeferred;
    private PlaybackService deferredService;
    private Nano deferredNano;

    private static class Loader {
        static volatile Server INSTANCE = new Server();
    }

    public static Server get() {
        return Loader.INSTANCE;
    }

    public PlaybackService getService() {
        return service;
    }

    public synchronized void setService(PlaybackService service) {
        this.service = service;
    }

    public String getAddress() {
        return getAddress(false);
    }

    public String getPageAddress(String tab) {
        return getAddress(false) + "/?tab=" + tab;
    }

    public String getAddress(String path) {
        return getAddress(true) + path;
    }

    public String getAddress(boolean local) {
        return "http://" + (local ? "127.0.0.1" : Util.getIp()) + ":" + Proxy.getPort();
    }

    public synchronized boolean start() {
        if (nano != null) return true;
        for (int i = 9978; i < 9999; i++) if (start(i)) return true;
        return false;
    }

    private boolean start(int port) {
        try {
            nano = new Nano(port, this);
            nano.start(500);
            Proxy.set(port);
            return true;
        } catch (Throwable e) {
            if (nano != null) nano.stop();
            nano = null;
            return false;
        }
    }

    boolean isCurrent(Nano current) {
        return nano == current;
    }

    /** A cast session serving local/proxied streams holds the server up. */
    public synchronized void acquireKeepAlive() {
        keepAlive++;
    }

    public void releaseKeepAlive() {
        Nano toStop = null;
        synchronized (this) {
            if (keepAlive > 0) keepAlive--;
            if (keepAlive > 0 || !stopDeferred) return;
            PlaybackService expectedService = deferredService;
            Nano expectedNano = deferredNano;
            stopDeferred = false;
            deferredService = null;
            deferredNano = null;
            // 判定与状态变更在同一临界区完成：新页面注册（setService/start 均同步）
            // 不可能插在判定与停服之间被误停
            if (service == expectedService && nano == expectedNano) {
                LogSession.get().stop();
                service = null;
                nano = null;
                toStop = expectedNano;
            } else if (expectedNano != null && expectedNano != nano) {
                // 已被新页面接管的是新 server；旧 server 无人停会常驻，单独停旧的
                toStop = expectedNano;
            }
            // expectedNano == nano（新页面复用同一 server）时不停车，归新页面所有
        }
        if (toStop != null) Task.execute(toStop::stop);
    }

    public synchronized void stop() {
        if (keepAlive > 0) {
            stopDeferred = true;
            deferredService = service;
            deferredNano = nano;
            return;
        }
        LogSession.get().stop();
        Nano current = nano;
        service = null;
        nano = null;
        if (current != null) Task.execute(current::stop);
    }
}
