package top.niunaijun.blackbox.bridge;

import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import top.niunaijun.blackbox.core.env.BEnvironment;

final class BridgeGuestFiles {
    private static final int MAX_CHUNK = 32 * 1024;
    private static final int MAX_WRITE = 64 * 1024;
    private static final int MAX_SCAN = 4096;
    private static final int MAX_PAGE = 100;
    private static final int FILE_FLAGS = OsConstants.O_RDONLY | OsConstants.O_NONBLOCK
            | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC;
    private static final int WRITE_BASE_FLAGS = OsConstants.O_WRONLY | OsConstants.O_CREAT
            | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC;

    private BridgeGuestFiles() {}

    static JSONObject list(String packageName, int userId, JSONObject args, long deadline) throws Exception {
        String scope = args.getString("scope");
        String path = args.optString("path", "");
        String[] parts = pathParts(path, true);
        int offset = args.optInt("offset", 0);
        if (offset < 0 || offset > MAX_SCAN) throw new IllegalArgumentException("Invalid offset");

        List<JSONObject> entries = new ArrayList<>();
        boolean complete = true;
        try (ParcelFileDescriptor directory = directory(scope, packageName, userId, parts, parts.length, false);
             DirectoryStream<Path> stream = Files.newDirectoryStream(new File(at(directory)).toPath())) {
            int visited = 0;
            for (Path child : stream) {
                if (++visited > MAX_SCAN || SystemClock.elapsedRealtime() >= deadline) {
                    complete = false;
                    break;
                }
                String name = child.getFileName().toString();
                if (!validComponent(name)) continue;
                StructStat stats;
                try {
                    stats = Os.lstat(at(directory) + "/" + name);
                } catch (ErrnoException missing) {
                    if (missing.errno == OsConstants.ENOENT) continue;
                    throw missing;
                }
                if (OsConstants.S_ISDIR(stats.st_mode)) {
                    entries.add(new JSONObject().put("name", name).put("type", "directory"));
                } else if (OsConstants.S_ISREG(stats.st_mode) && stats.st_nlink == 1) {
                    entries.add(new JSONObject().put("name", name).put("type", "file")
                            .put("size_bytes", stats.st_size));
                }
            }
        }
        entries.sort(Comparator.comparing(entry -> entry.optString("name")));
        JSONArray page = new JSONArray();
        int end = Math.min(entries.size(), offset + MAX_PAGE);
        for (int i = offset; i < end; i++) page.put(entries.get(i));
        return new JSONObject().put("scope", scope).put("path", path).put("entries", page)
                .put("scan_complete", complete).put("next_offset", end < entries.size() ? end : JSONObject.NULL);
    }

    static JSONObject read(String packageName, int userId, JSONObject args, long deadline) throws Exception {
        String scope = args.getString("scope");
        String path = args.getString("path");
        String[] parts = pathParts(path, false);
        long offset = args.optLong("offset", 0);
        int length = args.optInt("length", MAX_CHUNK);
        if (offset < 0 || length < 1 || length > MAX_CHUNK || offset > Long.MAX_VALUE - length) {
            throw new IllegalArgumentException("Invalid file range");
        }

        byte[] bytes = new byte[length];
        long size;
        int read = 0;
        try (ParcelFileDescriptor parent = directory(scope, packageName, userId, parts, parts.length - 1, false);
             ParcelFileDescriptor file = open(at(parent) + "/" + parts[parts.length - 1], FILE_FLAGS, 0)) {
            StructStat stats = Os.fstat(file.getFileDescriptor());
            if (!OsConstants.S_ISREG(stats.st_mode) || stats.st_nlink != 1) {
                throw new IllegalArgumentException("Path is not a regular guest file");
            }
            size = stats.st_size;
            Os.lseek(file.getFileDescriptor(), offset, OsConstants.SEEK_SET);
            while (read < length && SystemClock.elapsedRealtime() < deadline) {
                int count = Os.read(file.getFileDescriptor(), bytes, read, length - read);
                if (count <= 0) break;
                read += count;
            }
        }
        long next = offset + read;
        return new JSONObject().put("scope", scope).put("path", path).put("size_bytes", size)
                .put("offset", offset).put("length", read).put("eof", next >= size)
                .put("data_base64", Base64.encodeToString(bytes, 0, read, Base64.NO_WRAP));
    }

    static JSONObject write(String packageName, int userId, JSONObject args, long deadline) throws Exception {
        String scope = args.getString("scope");
        String path = args.getString("path");
        String[] parts = pathParts(path, false);
        String encoded = args.getString("data_base64");
        if (encoded.isEmpty() || encoded.length() > 4 * ((MAX_WRITE + 2) / 3)) {
            throw new IllegalArgumentException("Invalid payload length");
        }
        byte[] bytes;
        try {
            bytes = Base64.decode(encoded, Base64.NO_WRAP);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid base64");
        }
        if (bytes.length < 1 || bytes.length > MAX_WRITE || !encoded.equals(Base64.encodeToString(bytes, Base64.NO_WRAP))) {
            throw new IllegalArgumentException("Invalid base64 payload");
        }
        boolean append = args.optBoolean("append", false);
        boolean createParents = args.optBoolean("create_parents", true);
        int flags = WRITE_BASE_FLAGS | (append ? OsConstants.O_APPEND : OsConstants.O_TRUNC);

        long finalSize;
        try (ParcelFileDescriptor parent = directory(scope, packageName, userId, parts, parts.length - 1, createParents);
             ParcelFileDescriptor file = open(at(parent) + "/" + parts[parts.length - 1], flags, 0600)) {
            StructStat stats = Os.fstat(file.getFileDescriptor());
            if (!OsConstants.S_ISREG(stats.st_mode) || stats.st_nlink != 1) {
                throw new IllegalArgumentException("Target is not a regular file");
            }
            int written = 0;
            while (written < bytes.length) {
                if (SystemClock.elapsedRealtime() >= deadline) {
                    throw new IOException("Write deadline exceeded");
                }
                int count = Os.write(file.getFileDescriptor(), bytes, written, bytes.length - written);
                if (count <= 0) throw new IOException("Short write");
                written += count;
            }
            finalSize = Os.fstat(file.getFileDescriptor()).st_size;
        }
        return new JSONObject().put("scope", scope).put("path", path)
                .put("bytes_written", bytes.length).put("size_bytes", finalSize);
    }

    static JSONObject delete(String packageName, int userId, JSONObject args) throws Exception {
        String scope = args.getString("scope");
        String path = args.getString("path");
        String[] parts = pathParts(path, false);
        try (ParcelFileDescriptor parent = directory(scope, packageName, userId, parts, parts.length - 1, false)) {
            String target = at(parent) + "/" + parts[parts.length - 1];
            StructStat stats = Os.lstat(target);
            if (!OsConstants.S_ISREG(stats.st_mode) || stats.st_nlink != 1) {
                throw new IllegalArgumentException("Path is not a regular guest file");
            }
            Os.remove(target);
        }
        return new JSONObject().put("scope", scope).put("path", path).put("deleted", true);
    }

    static boolean unavailable(Exception error) {
        if (error instanceof ErrnoException) {
            int errno = ((ErrnoException) error).errno;
            return errno == OsConstants.ENOENT || errno == OsConstants.ENOTDIR
                    || errno == OsConstants.ELOOP || errno == OsConstants.EACCES || errno == OsConstants.EPERM;
        }
        return error instanceof java.nio.file.NoSuchFileException || error instanceof java.nio.file.AccessDeniedException
                || error instanceof java.nio.file.NotDirectoryException;
    }

    private static ParcelFileDescriptor directory(String scope, String packageName, int userId,
                                                    String[] path, int length, boolean createMissingDirs)
            throws Exception {
        File root;
        File appAnchor;
        switch (scope) {
            case "obb":
            case "external_files":
                File virtualExternal = BEnvironment.getExternalVirtualRoot();
                if (virtualExternal == null) throw new java.nio.file.NoSuchFileException(scope);
                appAnchor = virtualExternal.getParentFile().getParentFile();
                root = scope.equals("obb") ? BEnvironment.getExternalObbDir(packageName, userId)
                        : BEnvironment.getExternalDataFilesDir(packageName, userId);
                break;
            case "files":
                appAnchor = BEnvironment.getVirtualRoot().getParentFile();
                root = BEnvironment.getDataFilesDir(packageName, userId);
                break;
            case "shared_prefs":
                appAnchor = BEnvironment.getVirtualRoot().getParentFile();
                root = new File(BEnvironment.getDataDir(packageName, userId), "shared_prefs");
                break;
            case "databases":
                appAnchor = BEnvironment.getVirtualRoot().getParentFile();
                root = BEnvironment.getDataDatabasesDir(packageName, userId);
                break;
            default:
                throw new IllegalArgumentException("Unknown guest file scope");
        }
        File trustedParent = appAnchor.getParentFile().getCanonicalFile();
        ParcelFileDescriptor current = openDirectory(new File(trustedParent, appAnchor.getName()).getPath());
        boolean success = false;
        try {
            for (Path segment : appAnchor.toPath().relativize(root.toPath())) {
                String name = segment.toString();
                if (!validComponent(name)) throw new IllegalArgumentException("Invalid virtual root");
                current = descend(current, name, createMissingDirs);
            }
            for (int i = 0; i < length; i++) current = descend(current, path[i], createMissingDirs);
            success = true;
            return current;
        } finally {
            if (!success) current.close();
        }
    }

    // Pin each directory while opening its child so a concurrent rename cannot redirect path resolution.
    private static ParcelFileDescriptor descend(ParcelFileDescriptor parent, String name, boolean createIfMissing)
            throws Exception {
        String childPath = at(parent) + "/" + name;
        ParcelFileDescriptor child;
        try {
            child = openDirectory(childPath);
        } catch (ErrnoException missing) {
            if (createIfMissing && missing.errno == OsConstants.ENOENT) {
                try {
                    Os.mkdir(childPath, 0700);
                } catch (ErrnoException exists) {
                    if (exists.errno != OsConstants.EEXIST) throw exists;
                }
                child = openDirectory(childPath);
            } else {
                throw missing;
            }
        }
        try {
            parent.close();
            return child;
        } catch (IOException error) {
            child.close();
            throw error;
        }
    }

    private static ParcelFileDescriptor openDirectory(String path) throws Exception {
        ParcelFileDescriptor directory = open(path, FILE_FLAGS, 0);
        boolean success = false;
        try {
            if (!OsConstants.S_ISDIR(Os.fstat(directory.getFileDescriptor()).st_mode)) {
                throw new java.nio.file.NotDirectoryException(path);
            }
            success = true;
            return directory;
        } finally {
            if (!success) directory.close();
        }
    }

    private static ParcelFileDescriptor open(String path, int flags, int mode) throws Exception {
        FileDescriptor descriptor = Os.open(path, flags, mode);
        try {
            return ParcelFileDescriptor.dup(descriptor);
        } finally {
            Os.close(descriptor);
        }
    }

    private static String at(ParcelFileDescriptor directory) {
        return "/proc/self/fd/" + directory.getFd();
    }

    static String[] pathParts(String path, boolean allowEmpty) {
        if (allowEmpty && path.isEmpty()) return new String[0];
        if (path == null || path.isEmpty() || path.length() > 512) {
            throw new IllegalArgumentException("Invalid guest path");
        }
        String[] parts = path.split("/", -1);
        if (parts.length > 32) throw new IllegalArgumentException("Invalid guest path");
        for (String part : parts) {
            if (!validComponent(part)) throw new IllegalArgumentException("Invalid guest path");
        }
        return parts;
    }

    private static boolean validComponent(String name) {
        if (name.isEmpty() || name.length() > 128 || name.equals(".") || name.equals("..")) return false;
        for (int i = 0; i < name.length(); i++) {
            char value = name.charAt(i);
            if (value == '/' || value == '\\' || value < 32 || value == 127) return false;
        }
        return true;
    }
}
