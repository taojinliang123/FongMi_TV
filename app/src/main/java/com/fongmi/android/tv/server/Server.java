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

    public void setService(PlaybackService service) {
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
        PlaybackService expectedService;
        Nano expectedNano;
        synchronized (this) {
            if (keepAlive > 0) keepAlive--;
            if (keepAlive > 0 || !stopDeferred) return;
            expectedService = deferredService;
            expectedNano = deferredNano;
            stopDeferred = false;
            deferredService = null;
            deferredNano = null;
        }
        // The deferred stop belongs to the page that requested it. If a
        // new playback page has since registered its service (e.g. the
        // user re-entered and stopped the cast from there), stopping now
        // would kill the new page's service/server before local resume.
        synchronized (this) {
            if (service != expectedService || nano != expectedNano) return;
        }
        stop();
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
