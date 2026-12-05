package top.niunaijun.blackboxa.bridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;

import org.json.JSONObject;

import top.niunaijun.blackbox.bridge.BridgeBrokerService;
import top.niunaijun.blackbox.bridge.BridgePolicy;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class BrokerClient implements ServiceConnection {
    private final Context context;
    private final TestHookClient testHooks;
    private final AtomicInteger sequence = new AtomicInteger();
    private final Map<Integer, CompletableFuture<Bundle>> pending = new ConcurrentHashMap<>();
    private final Messenger replies = new Messenger(new Handler(Looper.getMainLooper(), this::received));
    private volatile Messenger endpoint;
    private boolean bound;

    BrokerClient(Context context) {
        this.context = context;
        testHooks = new TestHookClient(context);
    }

    void bind() {
        Intent intent = new Intent(context, BridgeBrokerService.class);
        try {
            bound = context.bindService(intent, this, Context.BIND_AUTO_CREATE);
            testHooks.bind();
        } catch (SecurityException ignored) {}
    }

    void unbind() {
        disconnect();
        testHooks.unbind();
        if (bound) {
            context.unbindService(this);
            bound = false;
        }
    }

    boolean connected() { return endpoint != null; }

    private void disconnect() {
        endpoint = null;
        for (CompletableFuture<Bundle> request : pending.values()) {
            request.completeExceptionally(new IllegalStateException("BlackBox broker disconnected"));
        }
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) { endpoint = new Messenger(binder); }
    @Override
    public void onServiceDisconnected(ComponentName name) { disconnect(); }

    @Override
    public void onBindingDied(ComponentName name) {
        unbind();
        bind();
    }

    private boolean received(Message message) {
        Bundle data = message.getData();
        CompletableFuture<Bundle> request = pending.get(message.arg1);
        if (request == null || !request.complete(data)) {
            ParcelFileDescriptor unexpected = data.getParcelable("file");
            if (unexpected != null) try { unexpected.close(); } catch (Exception ignored) {}
        }
        return true;
    }

    Bundle call(String method, JSONObject params, ParcelFileDescriptor file, long timeout) throws Exception {
        return call(method, params, file, null, timeout);
    }

    Bundle call(String method, JSONObject params, ParcelFileDescriptor file,
                ArrayList<ParcelFileDescriptor> splitFiles, long timeout) throws Exception {
        if ("device.execute".equals(method) && BridgePolicy.isTestHookCommand(params.optString("command"))) {
            return testHooks.request(method, params);
        }
        Messenger target = endpoint;
        if (target == null) throw new IllegalStateException("BlackBox broker not connected");
        int id = sequence.incrementAndGet();
        CompletableFuture<Bundle> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            Message message = Message.obtain(null, BridgePolicy.REQUEST);
            message.arg1 = id;
            message.replyTo = replies;
            Bundle data = new Bundle();
            data.putString("method", method);
            data.putString("params", params.toString());
            if (file != null) data.putParcelable("file", file);
            if (splitFiles != null && !splitFiles.isEmpty()) {
                data.putParcelableArrayList("split_files", splitFiles);
            }
            message.setData(data);
            target.send(message);
            return future.get(Math.max(1, timeout), TimeUnit.MILLISECONDS);
        } catch (Exception error) {
            future.cancel(false);
            throw error;
        } finally {
            pending.remove(id);
        }
    }
}
