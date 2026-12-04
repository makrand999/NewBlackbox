package top.niunaijun.blackbox.gms.embedded;

import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * HTTPS transport for Google device checkin and /auth token endpoints.
 */
public final class EmbeddedGoogleTransport {
    private static final int IO_BUFFER_SIZE = 8192;
    private static final int MAX_RESPONSE_BYTES = 4194304;

    private byte[] post(String url, String contentType, byte[] body, String userAgent) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", contentType);
            conn.setRequestProperty("Accept-Encoding", "gzip");
            conn.setRequestProperty("User-Agent", userAgent);
            if (url.endsWith("/checkin")) {
                conn.setRequestProperty("Content-Encoding", "gzip");
            }
            if (url.endsWith("/auth")) {
                for (String pair : new String(body, StandardCharsets.UTF_8).split("&")) {
                    if (pair.startsWith("app=")) {
                        conn.setRequestProperty("app", URLDecoder.decode(pair.substring(4), "UTF-8"));
                    } else if (pair.startsWith("androidId=")) {
                        conn.setRequestProperty("device", URLDecoder.decode(pair.substring(10), "UTF-8"));
                    }
                }
            }
            try (OutputStream os = url.endsWith("/checkin")
                    ? new GZIPOutputStream(conn.getOutputStream())
                    : conn.getOutputStream()) {
                os.write(body);
            }
            int code = conn.getResponseCode();
            InputStream rawStream = (code < 200 || code >= 300) ? conn.getErrorStream() : conn.getInputStream();
            if (rawStream == null) {
                throw new IOException("Google service returned HTTP " + code);
            }
            if ("gzip".equalsIgnoreCase(conn.getContentEncoding())) {
                rawStream = new GZIPInputStream(rawStream);
            }
            try (InputStream is = rawStream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[IO_BUFFER_SIZE];
                int read;
                while ((read = is.read(buf)) != -1) {
                    if (out.size() + read > MAX_RESPONSE_BYTES) {
                        throw new IOException("Google response too large");
                    }
                    out.write(buf, 0, read);
                }
                if (url.endsWith("/auth") || code == 200) {
                    return out.toByteArray();
                }
                String msg = new String(out.toByteArray(), StandardCharsets.UTF_8).replaceAll("[^\\x20-\\x7e]", " ");
                if (msg.length() > 200) {
                    msg = msg.substring(0, 200);
                }
                throw new IOException("Google check-in returned HTTP " + code + ": " + msg);
            }
        } finally {
            conn.disconnect();
        }
    }

    public Map<String, String> auth(Map<String, String> fields) throws IOException {
        fields.put("sdk_version", String.valueOf(Build.VERSION.SDK_INT));
        fields.put("lang", Locale.getDefault().toString());
        fields.put("device_country", Locale.getDefault().getCountry().toLowerCase(Locale.US));
        byte[] form = MicroGAuthProtocol.form(fields);
        String ua = "GoogleAuth/1.4 (" + Build.DEVICE + " " + Build.ID + "); gzip";
        return MicroGAuthProtocol.response(post(
                "https://android.googleapis.com/auth",
                "application/x-www-form-urlencoded",
                form,
                ua));
    }

    public byte[] checkin(byte[] protoBytes) throws IOException {
        String ua = "Android-Checkin/2.0 (" + Build.DEVICE + " " + Build.ID + "); gzip";
        return post(
                "https://android.clients.google.com/checkin",
                "application/x-protobuffer",
                protoBytes,
                ua);
    }
}
