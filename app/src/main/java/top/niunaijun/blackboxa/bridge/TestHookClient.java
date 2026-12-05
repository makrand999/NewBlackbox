package top.niunaijun.blackboxa.bridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;

import org.json.JSONObject;

import top.niunaijun.blackbox.bridge.BridgeBrokerService;
import top.niunaijun.blackbox.bridge.BridgePolicy;
import top.niunaijun.blackbox.bridge.IBridgeTestHooks;

public final class TestHookClient implements ServiceConnection {
    private final Context context;
    private volatile IBridgeTestHooks endpoint;
    private boolean bound;

    public TestHookClient(Context context) {
        this.context = context.getApplicationContext();
    }

    public void bind() {
        if (bound) return;
        Intent intent = new Intent(context, BridgeBrokerService.class).setAction(BridgePolicy.ACTION_TEST_HOOKS);
        try {
            bound = context.bindService(intent, this, Context.BIND_AUTO_CREATE);
        } catch (SecurityException ignored) {
            endpoint = null;
        }
    }

    public void unbind() {
        endpoint = null;
        if (bound) {
            context.unbindService(this);
            bound = false;
        }
    }

    public boolean connected() {
        return endpoint != null;
    }

    public Bundle request(String method, JSONObject args) throws RemoteException {
        IBridgeTestHooks current = endpoint;
        if (current == null) throw new IllegalStateException("Test hook broker not connected");
        return current.request(method, args.toString());
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) {
        if (bound) endpoint = IBridgeTestHooks.Stub.asInterface(binder);
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        endpoint = null;
    }

    @Override
    public void onBindingDied(ComponentName name) {
        if (!bound) return;
        unbind();
        bind();
    }

    @Override
    public void onNullBinding(ComponentName name) {
        unbind();
    }
}
