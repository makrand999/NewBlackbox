package top.niunaijun.blackboxa.bridge;

import android.os.Build;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class AdbTailnetServer {
    private static final int[] CANDIDATE_PORTS = {5555, 15555, 15556, 15557};

    private final AdbCommandExecutor executor;
    private final Runnable onAllDisconnected;
    private final Set<AdbProtocol.Session> sessions = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private ExecutorService workers;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private InetAddress boundAddress;
    private volatile String listenAddress = "";
    private volatile boolean stopped;

    AdbTailnetServer(AdbCommandExecutor executor, Runnable onAllDisconnected) {
        this.executor = executor;
        this.onAllDisconnected = onAllDisconnected;
    }

    synchronized void sync(Tailnet tailnet) {
        if (stopped) return;
        if (tailnet == null) {
            stopServerOnly();
            return;
        }
        if (serverSocket != null && !serverSocket.isClosed() && tailnet.address.equals(boundAddress)) {
            return;
        }
        stopServerOnly();
        startOn(tailnet.address);
    }

    String getListenAddress() {
        return listenAddress;
    }

    boolean hasActiveClients() {
        return !sessions.isEmpty();
    }

    synchronized void stop() {
        stopped = true;
        stopServerOnly();
        executor.cleanupAll();
    }

    private void startOn(InetAddress address) {
        ServerSocket socket = null;
        int port = -1;
        for (int candidate : CANDIDATE_PORTS) {
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(address, candidate), 16);
                socket = s;
                port = candidate;
                break;
            } catch (IOException ignored) {}
        }
        if (socket == null) {
            listenAddress = "";
            boundAddress = null;
            return;
        }
        serverSocket = socket;
        boundAddress = address;
        listenAddress = address.getHostAddress() + ":" + port;
        workers = Executors.newCachedThreadPool();
        String banner = buildBanner();
        ServerSocket activeSocket = socket;
        ExecutorService activeWorkers = workers;
        acceptThread = new Thread(() -> acceptLoop(activeSocket, activeWorkers, banner), "blackbox-adb-tailnet");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop(ServerSocket socket, ExecutorService activeWorkers, String banner) {
        while (!stopped && socket == serverSocket && !socket.isClosed()) {
            try {
                Socket client = socket.accept();
                client.setTcpNoDelay(true);
                final AdbProtocol.Session[] holder = new AdbProtocol.Session[1];
                AdbProtocol.Session session = new AdbProtocol.Session(
                        client,
                        banner,
                        executor::handleService,
                        activeWorkers,
                        () -> {
                            sessions.remove(holder[0]);
                            if (sessions.isEmpty() && onAllDisconnected != null) {
                                onAllDisconnected.run();
                            }
                        }
                );
                holder[0] = session;
                sessions.add(session);
                activeWorkers.execute(session);
            } catch (IOException e) {
                if (!socket.isClosed()) {
                    try { Thread.sleep(200); } catch (InterruptedException ignored) { break; }
                }
            }
        }
    }

    private void stopServerOnly() {
        listenAddress = "";
        boundAddress = null;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) {}
            serverSocket = null;
        }
        for (AdbProtocol.Session session : sessions) {
            session.close();
        }
        sessions.clear();
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
        if (workers != null) {
            workers.shutdownNow();
            workers = null;
        }
    }

    private static String buildBanner() {
        String model = (Build.MODEL == null ? "android" : Build.MODEL).replace(';', '_').replace('\0', '_');
        return "device::ro.product.name=newblackbox;ro.product.model=" + model
                + ";ro.product.device=blackbox;features=shell_v2,cmd";
    }
}
