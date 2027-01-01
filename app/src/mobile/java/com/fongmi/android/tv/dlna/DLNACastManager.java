package com.fongmi.android.tv.dlna;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Device;
import com.fongmi.android.tv.service.DLNACastService;

import org.jupnp.android.AndroidUpnpService;
import org.jupnp.controlpoint.ControlPoint;
import org.jupnp.model.message.header.STAllHeader;
import org.jupnp.model.meta.RemoteDevice;
import org.jupnp.model.meta.RemoteService;
import org.jupnp.model.types.UDADeviceType;
import org.jupnp.model.types.UDAServiceType;
import org.jupnp.registry.DefaultRegistryListener;
import org.jupnp.registry.Registry;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.stream.Collectors;

public class DLNACastManager extends DefaultRegistryListener implements ServiceConnection {

    private static final UDADeviceType RENDERER_TYPE = new UDADeviceType("MediaRenderer", 1);
    private static final UDAServiceType AVT_TYPE = new UDAServiceType("AVTransport", 1);
    private static final UDAServiceType RENDERING_TYPE = new UDAServiceType("RenderingControl", 1);
    /** Keep discovery warm briefly after the dialog closes so reopening does not cold-search. */
    private static final long WARM_MS = 60_000;

    private final Set<DeviceListener> listeners = new CopyOnWriteArraySet<>();
    private final Runnable warmRelease = this::releaseIfIdle;

    private AndroidUpnpService upnpService;
    private Context appContext;
    private boolean bound;
    private int sessionHolds;

    public static DLNACastManager get() {
        return Loader.INSTANCE;
    }

    private static boolean isRenderer(RemoteDevice device) {
        // A MediaRenderer without AVTransport cannot be cast to; listing it
        // only produces a dead entry that fails on tap.
        return device.getType().implementsVersion(RENDERER_TYPE) && device.findService(AVT_TYPE) != null;
    }

    @Override
    public void remoteDeviceAdded(Registry registry, RemoteDevice device) {
        if (isRenderer(device)) notifyAdded(Device.get(device));
    }

    @Override
    public void remoteDeviceRemoved(Registry registry, RemoteDevice device) {
        if (device.getType().implementsVersion(RENDERER_TYPE)) notifyRemoved(Device.get(device));
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) {
        if (!bound) return;
        attach((AndroidUpnpService) binder);
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        // The binding is gone; without clearing bound, init() would think
        // it is still connected and discovery would never restart.
        detach();
        bound = false;
        if (appContext != null && (!listeners.isEmpty() || sessionHolds > 0)) App.post(() -> init(appContext), 1000);
    }

    public void addDeviceListener(DeviceListener listener) {
        listeners.add(listener);
        App.removeCallbacks(warmRelease);
    }

    public void removeDeviceListener(DeviceListener listener) {
        listeners.remove(listener);
        scheduleWarmRelease();
    }

    private void notifyAdded(Device bean) {
        for (DeviceListener listener : listeners) App.post(() -> {
            if (listeners.contains(listener)) listener.onDeviceAdded(bean);
        });
    }

    private void notifyRemoved(Device bean) {
        for (DeviceListener listener : listeners) App.post(() -> {
            if (listeners.contains(listener)) listener.onDeviceRemoved(bean);
        });
    }

    public void init(Context context) {
        appContext = context.getApplicationContext();
        App.removeCallbacks(warmRelease);
        if (bound && upnpService != null) search();
        else if (!bound) bind(appContext);
    }

    public void search() {
        if (upnpService != null) upnpService.getControlPoint().search(new STAllHeader());
    }

    public List<Device> getRegistered() {
        if (upnpService == null) return List.of();
        return upnpService.getRegistry().getDevices(RENDERER_TYPE).stream()
                .map(d -> (RemoteDevice) d).filter(DLNACastManager::isRenderer)
                .map(Device::get).collect(Collectors.toList());
    }

    public RemoteDevice findDevice(Device bean) {
        if (upnpService == null) return null;
        return upnpService.getRegistry().getDevices(RENDERER_TYPE).stream().filter(d -> d.getIdentity().getUdn().getIdentifierString().equals(bean.getUuid())).map(d -> (RemoteDevice) d).findFirst().orElse(null);
    }

    public RemoteService findAVTransport(Device bean) {
        RemoteDevice rd = findDevice(bean);
        return rd != null ? rd.findService(AVT_TYPE) : null;
    }

    public RemoteService findRenderingControl(Device bean) {
        RemoteDevice rd = findDevice(bean);
        return rd != null ? rd.findService(RENDERING_TYPE) : null;
    }

    public ControlPoint getControlPoint() {
        return upnpService != null ? upnpService.getControlPoint() : null;
    }

    /** A live cast session holds the UPnP service; dialog close must not unbind it. */
    public void acquireSession(Context context) {
        sessionHolds++;
        init(context);
    }

    public void releaseSession() {
        if (sessionHolds > 0) sessionHolds--;
        scheduleWarmRelease();
    }

    public void release(Context context, DeviceListener listener) {
        appContext = context.getApplicationContext();
        removeDeviceListener(listener);
    }

    private void scheduleWarmRelease() {
        if (!listeners.isEmpty() || sessionHolds > 0) return;
        App.post(warmRelease, WARM_MS);
    }

    private void releaseIfIdle() {
        if (!listeners.isEmpty() || sessionHolds > 0 || appContext == null) return;
        detach();
        unbind(appContext);
    }

    private void bind(Context context) {
        bound = context.bindService(new Intent(context, DLNACastService.class), this, Context.BIND_AUTO_CREATE);
    }

    private void unbind(Context context) {
        if (!bound) return;
        try {
            context.unbindService(this);
        } catch (IllegalArgumentException ignored) {
        }
        bound = false;
    }

    private void attach(AndroidUpnpService service) {
        detach();
        upnpService = service;
        upnpService.getRegistry().addListener(this);
        search();
        // Devices found before this listener attached are replayed by the
        // dialog via getRegistered(); also push them to current listeners.
        for (Device device : getRegistered()) notifyAdded(device);
    }

    private void detach() {
        if (upnpService != null) upnpService.getRegistry().removeListener(this);
        upnpService = null;
    }

    public interface DeviceListener {

        void onDeviceAdded(Device device);

        void onDeviceRemoved(Device device);
    }

    private static class Loader {
        static final DLNACastManager INSTANCE = new DLNACastManager();
    }
}
