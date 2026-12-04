package top.niunaijun.blackbox.fake.delegate;

import android.app.IServiceConnection;
import android.content.ComponentName;
import android.content.Intent;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import black.android.app.BRIServiceConnectionO;
import top.niunaijun.blackbox.bridge.hooks.DynamicHookRuntime;
import top.niunaijun.blackbox.utils.compat.BuildCompat;


public class ServiceConnectionDelegate extends IServiceConnection.Stub {
    private static final String DESCRIPTOR = "android.app.IServiceConnection";
    private static final Map<IBinder, ServiceConnectionDelegate> sServiceConnectDelegate = new ConcurrentHashMap<>();
    private final IServiceConnection mConn;
    private final ComponentName mComponentName;
    private final Intent mIntent;

    private ServiceConnectionDelegate(IServiceConnection mConn, ComponentName targetComponent, Intent intent) {
        this.mConn = mConn;
        this.mComponentName = targetComponent;
        this.mIntent = intent;
    }

    public static ServiceConnectionDelegate getDelegate(IBinder iBinder) {
        return sServiceConnectDelegate.get(iBinder);
    }

    public static IServiceConnection createProxy(IServiceConnection base, Intent intent) {
        return createInternal(base, intent != null ? intent.getComponent() : null, intent);
    }

    public static IServiceConnection createHostProxy(IServiceConnection base, Intent intent) {
        return createInternal(base, null, intent);
    }

    private static IServiceConnection createInternal(IServiceConnection base, ComponentName targetComponent, Intent intent) {
        final IBinder iBinder = base.asBinder();
        ServiceConnectionDelegate delegate = sServiceConnectDelegate.get(iBinder);
        if (delegate == null) {
            try {
                iBinder.linkToDeath(new IBinder.DeathRecipient() {
                    @Override
                    public void binderDied() {
                        sServiceConnectDelegate.remove(iBinder);
                        iBinder.unlinkToDeath(this, 0);
                    }
                }, 0);
            } catch (RemoteException e) {
                e.printStackTrace();
            }
            delegate = new ServiceConnectionDelegate(base, targetComponent, intent);
            sServiceConnectDelegate.put(iBinder, delegate);
        }
        return delegate;
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == IBinder.FIRST_CALL_TRANSACTION) {
            data.enforceInterface(DESCRIPTOR);
            ComponentName name = data.readInt() != 0 ? ComponentName.CREATOR.createFromParcel(data) : null;
            IBinder service = data.readStrongBinder();
            boolean dead = BuildCompat.isOreo() && data.dataAvail() >= 4 && data.readInt() != 0;
            connected(name, service, dead);
            if ((flags & IBinder.FLAG_ONEWAY) == 0 && reply != null) {
                reply.writeNoException();
            }
            return true;
        }
        return super.onTransact(code, data, reply, flags);
    }

    @Override
    public void connected(ComponentName name, IBinder service) throws RemoteException {
        connected(name, service, false);
    }

    public void connected(ComponentName name, IBinder service, boolean dead) throws RemoteException {
        ComponentName resolved = mComponentName != null ? mComponentName : name;
        IBinder effectiveService = service;
        if (effectiveService != null) {
            int userId = top.niunaijun.blackbox.app.BActivityThread.getUserId();
            ComponentName targetComp = mIntent != null ? mIntent.getComponent() : null;
            if (top.niunaijun.blackbox.gms.GmsBridge.isEmbeddedGmsEnabled(userId)
                    && top.niunaijun.blackbox.gms.GmsBridge.isGmsService(resolved, targetComp, mIntent)) {
                String descriptor = null;
                try {
                    descriptor = effectiveService.getInterfaceDescriptor();
                } catch (RemoteException ignored) {
                }
                if (top.niunaijun.blackbox.gms.GmsServiceBrokerProxy.DESCRIPTOR.equals(descriptor)) {
                    effectiveService = top.niunaijun.blackbox.gms.GmsServiceBrokerProxy.wrap(
                            effectiveService,
                            top.niunaijun.blackbox.app.BActivityThread.getAppPackageName(),
                            userId);
                }
            }
            effectiveService = DynamicHookRuntime.interceptBoundBinder(mIntent, resolved, effectiveService);
        }
        if (BuildCompat.isOreo()) {
            BRIServiceConnectionO.get(mConn).connected(resolved, effectiveService, dead);
        } else {
            mConn.connected(resolved, effectiveService);
        }
    }
}
