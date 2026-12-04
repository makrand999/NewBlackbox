package top.niunaijun.blackbox.gms.embedded;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.AtomicFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Fetches and caches Google account avatars (scaled to 128px PNG).
 */
public final class GoogleProfileImages {
    private static final int IO_BUFFER_SIZE = 8192;

    private GoogleProfileImages() {
    }

    public static byte[] cached(Context context, String email) {
        try {
            AtomicFile f = file(context, email);
            if (f.getBaseFile().exists() && f.getBaseFile().length() <= 65536) {
                return f.readFully();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static void download(Context context, String email, String photoUrl) throws Exception {
        if (!trustedPhotoUrl(photoUrl)) {
            return;
        }
        byte[] raw = get(photoUrl, null, 1048576);
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
        if (opts.outWidth <= 0 || opts.outHeight <= 0 || opts.outWidth > 4096 || opts.outHeight > 4096) {
            return;
        }
        int sample = 1;
        while (Math.max(opts.outWidth, opts.outHeight) / sample > 256) {
            sample *= 2;
        }
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = sample;
        Bitmap decoded = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
        if (decoded == null) {
            return;
        }
        int maxDim = Math.max(decoded.getWidth(), decoded.getHeight());
        Bitmap scaled = Bitmap.createScaledBitmap(
                decoded,
                Math.max(1, (decoded.getWidth() * 128) / maxDim),
                Math.max(1, (decoded.getHeight() * 128) / maxDim),
                true);
        try {
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.PNG, 100, png);
            if (png.size() > 65536) {
                return;
            }
            AtomicFile f = file(context, email);
            FileOutputStream fos = f.startWrite();
            try {
                fos.write(png.toByteArray());
                f.finishWrite(fos);
            } catch (Exception e) {
                f.failWrite(fos);
                throw e;
            }
        } finally {
            if (scaled != decoded) {
                scaled.recycle();
            }
            decoded.recycle();
        }
    }

    private static AtomicFile file(Context context, String email) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(email.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) {
            hex.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        File dir = new File(context.getCacheDir(), "blackbox-google-avatars");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Avatar cache unavailable");
        }
        return new AtomicFile(new File(dir, hex + ".png"));
    }

    public static byte[] get(String url, String bearerToken, int maxBytes) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setInstanceFollowRedirects(false);
            if (bearerToken != null) {
                conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
            }
            if (conn.getResponseCode() != 200) {
                throw new IOException("Google profile download was not successful");
            }
            try (InputStream is = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[IO_BUFFER_SIZE];
                int read;
                while ((read = is.read(buf)) != -1) {
                    if (out.size() + read > maxBytes) {
                        throw new IOException("Google profile response too large");
                    }
                    out.write(buf, 0, read);
                }
                return out.toByteArray();
            }
        } finally {
            conn.disconnect();
        }
    }

    public static void invalidate(Context context, String email) {
        try {
            file(context, email).delete();
        } catch (Exception ignored) {
        }
    }

    public static boolean trustedPhotoUrl(String url) {
        try {
            URI uri = new URI(url);
            String host = uri.getHost();
            if ("https".equalsIgnoreCase(uri.getScheme())
                    && uri.getRawUserInfo() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && host != null) {
                String lower = host.toLowerCase(Locale.US);
                return lower.endsWith(".googleusercontent.com") || lower.endsWith(".ggpht.com");
            }
        } catch (Exception ignored) {
        }
        return false;
    }
}
