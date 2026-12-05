package top.niunaijun.blackboxa.bridge;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.IOException;
import java.net.InetAddress;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

public final class EnrollmentActivity extends Activity {
    static final String SETTINGS = "bridge-enrollment";
    private static final MediaType JSON = MediaType.get("application/json");
    private static final OkHttpClient ENROLLMENT_CLIENT = new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).callTimeout(15, TimeUnit.SECONDS).build();

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT < 29) {
            finish();
            return;
        }
        setTitle("Test Bridge connection");
        SharedPreferences settings = getSharedPreferences(SETTINGS, MODE_PRIVATE);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int inset = Math.round(16 * getResources().getDisplayMetrics().density);
        layout.setPadding(inset, inset, inset, inset);
        TextView info = new TextView(this);
        info.setText(statusSummary(settings));
        EditText endpoint = new EditText(this);
        endpoint.setHint("VPS HTTPS address");
        endpoint.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        String savedEndpoint = settings.getString("endpoint", "");
        endpoint.setText(savedEndpoint.isEmpty() ? Tailnet.vpsOrigin(this) : savedEndpoint);
        EditText password = new EditText(this);
        password.setHint("Device enrollment password (optional on Tailscale)");
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSaveEnabled(false);
        Button start = new Button(this);
        start.setText("Connect");
        start.setOnClickListener(view -> {
            HttpUrl url = validEndpoint(endpoint.getText().toString().trim());
            String enteredPassword = password.getText().toString();
            if (url == null || enteredPassword.length() > 256) {
                info.setText("Enter a valid HTTPS VPS address and password.");
                return;
            }
            String savedId = settings.getString("device_id", "");
            if (enteredPassword.isEmpty()) {
                if (url.toString().equals(settings.getString("endpoint", "")) && !savedId.isEmpty()) {
                    startTransport();
                    info.setText("Connecting to the saved VPS.");
                    return;
                }
                Tailnet tailnet = Tailnet.current(this);
                if (tailnet != null && isTailnetVpsOrigin(this, url)) {
                    start.setEnabled(false);
                    info.setText("Auto-enrolling over Tailscale…");
                    new Thread(() -> {
                        try {
                            String deviceId = enrollTailnet(this, url, tailnet);
                            runOnUiThread(() -> {
                                if (isFinishing() || isDestroyed()) return;
                                saveAndStart(settings, url, deviceId);
                                start.setEnabled(true);
                                info.setText("Enrolled via Tailscale. Return to the test runner for connection status.");
                            });
                        } catch (Exception error) {
                            runOnUiThread(() -> {
                                if (isFinishing() || isDestroyed()) return;
                                start.setEnabled(true);
                                info.setText("Tailscale enrollment failed. Enter the enrollment password as fallback.");
                            });
                        }
                    }, "blackbox-tailnet-enrollment").start();
                } else {
                    info.setText("Enter the enrollment password for this VPS, or connect Tailscale.");
                }
                return;
            }
            start.setEnabled(false);
            password.setText("");
            info.setText("Enrolling on the VPS…");
            new Thread(() -> {
                try {
                    String deviceId = enroll(url, enteredPassword);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        saveAndStart(settings, url, deviceId);
                        start.setEnabled(true);
                        info.setText("Enrolled. Return to the test runner for connection status.");
                    });
                } catch (Exception error) {
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        start.setEnabled(true);
                        info.setText("Enrollment failed. Check the VPS address and password.");
                    });
                }
            }, "blackbox-enrollment").start();
        });
        Button stop = new Button(this);
        stop.setText("Stop test transport");
        stop.setOnClickListener(view -> {
            if (!start.isEnabled()) return;
            stopService(new Intent(this, TransportService.class));
            info.setText("Transport stopped.");
        });
        layout.addView(info);
        layout.addView(endpoint);
        layout.addView(password);
        layout.addView(start);
        layout.addView(stop);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(layout);
        setContentView(scroll);
    }

    private String statusSummary(SharedPreferences settings) {
        Tailnet tailnet = Tailnet.current(this);
        String savedId = settings.getString("device_id", "");
        String adb = TransportService.getAdbListenAddress();
        StringBuilder sb = new StringBuilder();
        if (!savedId.isEmpty()) {
            sb.append("Enrolled device: ").append(savedId);
        } else if (tailnet != null) {
            sb.append("Tailscale detected (").append(tailnet.hostAddress())
                    .append("). Auto-enrollment is enabled; password is optional.");
        } else {
            sb.append("Enter your VPS address and enrollment password (or connect Tailscale for automatic setup).");
        }
        if (adb != null && !adb.isEmpty()) {
            sb.append("\nTailscale ADB: adb connect ").append(adb);
        }
        return sb.toString();
    }

    private void saveAndStart(SharedPreferences settings, HttpUrl url, String deviceId) {
        settings.edit().putString("endpoint", url.toString()).putString("device_id", deviceId).apply();
        startTransport();
    }

    static boolean isTailnetVpsOrigin(HttpUrl url) {
        return isTailnetVpsOrigin(null, url);
    }

    static boolean isTailnetVpsOrigin(android.content.Context context, HttpUrl url) {
        HttpUrl vps = validEndpoint(Tailnet.vpsOrigin(context));
        return url != null && vps != null && url.host().equalsIgnoreCase(vps.host());
    }

    private void startTransport() {
        startForegroundService(new Intent(this, TransportService.class));
    }

    private static String enroll(HttpUrl url, String password) throws Exception {
        return enroll(ENROLLMENT_CLIENT, url, "enroll", new JSONObject().put("password", password));
    }

    static String enrollTailnet(HttpUrl origin, Tailnet tailnet) throws Exception {
        return enrollTailnet(null, origin, tailnet);
    }

    static String enrollTailnet(android.content.Context context, HttpUrl origin, Tailnet tailnet) throws Exception {
        InetAddress address = InetAddress.getByName(Tailnet.vpsAddress(context));
        OkHttpClient client = ENROLLMENT_CLIENT.newBuilder()
                .proxy(java.net.Proxy.NO_PROXY)
                .socketFactory(tailnet.network.getSocketFactory())
                .dns(host -> Collections.singletonList(address))
                .build();
        return enroll(client, origin, "enroll-tailnet", new JSONObject());
    }

    private static String enroll(OkHttpClient client, HttpUrl url, String route, JSONObject request)
            throws Exception {
        request.put("public_key", DeviceIdentity.publicKey());
        Request call = new Request.Builder().url(bridgeUrl(url, "/v1/device-auth/" + route))
                .post(RequestBody.create(request.toString(), JSON)).build();
        try (Response response = client.newCall(call).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null || response.peekBody(4097).bytes().length > 4096) {
                throw new IOException("Enrollment failed");
            }
            String id = new JSONObject(body.string()).getString("device_id");
            if (!id.matches("[A-Za-z0-9_.-]{1,100}")) throw new IOException("Invalid device ID");
            return id;
        }
    }

    static HttpUrl validEndpoint(String value) {
        if (value.isEmpty()) return null;
        HttpUrl url = HttpUrl.parse(value.contains("://") ? value : "https://" + value);
        if (url == null || !url.isHttps() || !url.username().isEmpty() || !url.password().isEmpty()
                || url.query() != null || url.fragment() != null
                || !url.encodedPath().matches("/(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_-]*")) return null;
        String path = url.encodedPath();
        return path.endsWith("/") ? url : url.newBuilder().addPathSegment("").build();
    }

    static HttpUrl bridgeUrl(HttpUrl origin, String route) {
        if (!route.matches("/v1/[a-zA-Z0-9/_-]+")) throw new IllegalArgumentException("Invalid bridge route");
        return origin.newBuilder().encodedPath(origin.encodedPath() + route.substring(1)).build();
    }
}
