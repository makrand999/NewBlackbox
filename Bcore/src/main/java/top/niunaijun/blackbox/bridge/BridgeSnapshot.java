package top.niunaijun.blackbox.bridge;

import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import top.niunaijun.blackbox.core.env.BEnvironment;

final class BridgeSnapshot {
    private static final int MAX_ENTRIES = 4096;
    private static final long MAX_BYTES = 128L * 1024 * 1024;
    private static final int MAX_PERSISTENT = 16;

    private final String id;
    private final String name;
    private final String packageName;
    private final File file;
    private final String apkDigest;
    private final String digest;
    private final long createdAtMs;
    private final boolean persistent;

    private BridgeSnapshot(String id, String name, String packageName, File file,
                           String apkDigest, String digest, long createdAtMs, boolean persistent) {
        this.id = id;
        this.name = name;
        this.packageName = packageName;
        this.file = file;
        this.apkDigest = apkDigest;
        this.digest = digest;
        this.createdAtMs = createdAtMs;
        this.persistent = persistent;
    }

    String id() { return id; }
    String name() { return name; }
    String packageName() { return packageName; }
    File file() { return file; }
    String apkDigest() { return apkDigest; }
    String digest() { return digest; }
    long createdAtMs() { return createdAtMs; }
    boolean persistent() { return persistent; }

    static BridgeSnapshot create(File file, String apkDigest, int user, String pkg, long deadline) throws Exception {
        return create(null, null, pkg, file, apkDigest, user, deadline, false);
    }

    static BridgeSnapshot create(String id, String name, String pkg, File file, String apkDigest,
                                 int user, long deadline, boolean persistent) throws Exception {
        File[] roots = roots(user, pkg);
        Budget budget = new Budget(deadline);
        if (file.getParentFile() != null) file.getParentFile().mkdirs();
        try {
            try (ZipOutputStream output = new ZipOutputStream(new BufferedOutputStream(
                    Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW)))) {
                for (int i = 0; i < roots.length; i++) {
                    if (roots[i].exists()) add(output, roots[i].toPath(), "v1/" + i, budget);
                }
            }
            return new BridgeSnapshot(id, name, pkg, file, apkDigest, checksum(file, deadline),
                    System.currentTimeMillis(), persistent);
        } catch (Exception error) {
            file.delete();
            throw error;
        }
    }

    private static void add(ZipOutputStream output, Path source, String name, Budget budget) throws IOException {
        budget.entry();
        if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            output.putNextEntry(new ZipEntry(name + "/"));
            output.closeEntry();
            try (java.nio.file.DirectoryStream<Path> children = Files.newDirectoryStream(source)) {
                for (Path child : children) {
                    add(output, child, name + "/" + child.getFileName(), budget);
                }
            }
        } else if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            output.putNextEntry(new ZipEntry(name));
            try (InputStream input = new BufferedInputStream(Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS))) {
                budget.copy(input, output);
            }
            output.closeEntry();
        } else {
            throw new IOException("Unsupported state entry");
        }
    }

    void restore(int user, String pkg, long deadline) throws Exception {
        if (!digest.equals(checksum(file, deadline))) throw new IOException("Snapshot digest mismatch");
        File[] roots = roots(user, pkg);
        Budget budget = new Budget(deadline);
        Set<Path> entries = new HashSet<>();
        try (ZipFile zip = new ZipFile(file)) {
            Enumeration<? extends ZipEntry> contents = zip.entries();
            while (contents.hasMoreElements()) {
                budget.entry();
                ZipEntry entry = contents.nextElement();
                String[] path = entry.getName().split("/", 3);
                if (path.length < 2 || !"v1".equals(path[0]) || !path[1].matches("[0-3]")) {
                    throw new IOException("Invalid snapshot entry");
                }
                Path root = roots[Integer.parseInt(path[1])].toPath().toAbsolutePath().normalize();
                Path target = path.length == 2 ? root : root.resolve(path[2]).normalize();
                if (!target.startsWith(root) || !entries.add(target)) throw new IOException("Invalid snapshot path");
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    if (target.equals(root)) throw new IOException("Invalid snapshot file");
                    Files.createDirectories(target.getParent());
                    try (InputStream input = zip.getInputStream(entry);
                         OutputStream output = new BufferedOutputStream(Files.newOutputStream(target,
                                 StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                                 StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))) {
                        budget.copy(input, output);
                    }
                }
            }
        }
    }

    static final class NamedSnapshotStore {
        private static final String MANIFEST = "manifest";
        private final File storeDir;

        NamedSnapshotStore(File bridgeDirectory) {
            this.storeDir = new File(bridgeDirectory, "named-snapshots");
        }

        synchronized BridgeSnapshot save(String id, String name, String apkDigest, String packageName,
                                         int userId, long deadline) throws Exception {
            if (name == null || !name.matches("[A-Za-z0-9_.-]{1,64}")) {
                throw new IllegalArgumentException("Invalid snapshot name");
            }
            if (!storeDir.isDirectory() && !storeDir.mkdirs()) {
                throw new IOException("Could not create snapshot directory");
            }
            List<BridgeSnapshot> entries = readEntries();
            List<BridgeSnapshot> remaining = new ArrayList<>();
            List<File> staleFiles = new ArrayList<>();
            for (BridgeSnapshot entry : entries) {
                if (name.equals(entry.name) && packageName.equals(entry.packageName)) {
                    staleFiles.add(entry.file);
                } else {
                    remaining.add(entry);
                }
            }
            if (remaining.size() >= MAX_PERSISTENT) {
                throw new IllegalStateException("Persistent snapshot limit reached");
            }
            File zipFile = new File(storeDir, id + ".zip");
            BridgeSnapshot created = BridgeSnapshot.create(id, name, packageName, zipFile, apkDigest,
                    userId, deadline, true);
            remaining.add(created);
            writeEntries(remaining);
            for (File stale : staleFiles) stale.delete();
            return created;
        }

        synchronized BridgeSnapshot find(String snapshotId, String snapshotName, String packageName) {
            List<BridgeSnapshot> entries = readEntries();
            if (snapshotId != null && !snapshotId.isEmpty()) {
                for (BridgeSnapshot entry : entries) {
                    if (snapshotId.equals(entry.id) && entry.file.isFile()) return entry;
                }
            }
            if (snapshotName != null && !snapshotName.isEmpty()) {
                if (packageName != null && !packageName.isEmpty()) {
                    for (BridgeSnapshot entry : entries) {
                        if (snapshotName.equals(entry.name) && packageName.equals(entry.packageName)
                                && entry.file.isFile()) {
                            return entry;
                        }
                    }
                }
                for (BridgeSnapshot entry : entries) {
                    if (snapshotName.equals(entry.name) && entry.file.isFile()) return entry;
                }
            }
            return null;
        }

        synchronized JSONArray list(String packageFilter) throws Exception {
            JSONArray out = new JSONArray();
            for (BridgeSnapshot entry : readEntries()) {
                if (packageFilter != null && !packageFilter.isEmpty() && !packageFilter.equals(entry.packageName)) {
                    continue;
                }
                if (!entry.file.isFile()) continue;
                out.put(toJson(entry));
            }
            return out;
        }

        synchronized boolean delete(String snapshotId) throws Exception {
            if (snapshotId == null || snapshotId.isEmpty()) return false;
            List<BridgeSnapshot> entries = readEntries();
            List<BridgeSnapshot> kept = new ArrayList<>();
            boolean deleted = false;
            for (BridgeSnapshot entry : entries) {
                if (snapshotId.equals(entry.id)) {
                    entry.file.delete();
                    deleted = true;
                } else {
                    kept.add(entry);
                }
            }
            if (deleted) writeEntries(kept);
            return deleted;
        }

        private List<BridgeSnapshot> readEntries() {
            JSONObject manifest = BridgePolicy.read(storeDir, MANIFEST);
            JSONArray array = manifest.optJSONArray("snapshots");
            List<BridgeSnapshot> out = new ArrayList<>();
            if (array == null) return out;
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                String id = item.optString("snapshot_id");
                String name = item.optString("name");
                String pkg = item.optString("package_name");
                String apkSha = item.optString("apk_sha256");
                String sha = item.optString("sha256");
                long createdAt = item.optLong("created_at_ms");
                if (id.isEmpty() || pkg.isEmpty() || sha.isEmpty()) continue;
                out.add(new BridgeSnapshot(id, name, pkg, new File(storeDir, id + ".zip"),
                        apkSha, sha, createdAt, true));
            }
            return out;
        }

        private void writeEntries(List<BridgeSnapshot> entries) throws Exception {
            JSONArray array = new JSONArray();
            for (BridgeSnapshot entry : entries) {
                array.put(toJson(entry));
            }
            BridgePolicy.write(storeDir, MANIFEST, new JSONObject().put("snapshots", array));
        }

        private static JSONObject toJson(BridgeSnapshot entry) throws Exception {
            return new JSONObject()
                    .put("snapshot_id", entry.id)
                    .put("name", entry.name == null ? JSONObject.NULL : entry.name)
                    .put("package_name", entry.packageName)
                    .put("apk_sha256", entry.apkDigest)
                    .put("sha256", entry.digest)
                    .put("created_at_ms", entry.createdAtMs)
                    .put("persistent", true);
        }
    }

    private static File[] roots(int user, String pkg) {
        return new File[] {BEnvironment.getDataDir(pkg, user), BEnvironment.getDeDataDir(pkg, user),
                BEnvironment.getExternalDataDir(pkg, user), BEnvironment.getExternalObbDir(pkg, user)};
    }

    private static String checksum(File file, long deadline) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new DigestInputStream(Files.newInputStream(file.toPath()), digest)) {
            byte[] bytes = new byte[32 * 1024];
            while (input.read(bytes) >= 0) {
                if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("Snapshot deadline exceeded");
            }
        }
        return BridgeBrokerService.hex(digest.digest());
    }

    private static final class Budget {
        private final long deadline;
        private int entries;
        private long bytes;

        Budget(long deadline) { this.deadline = deadline; }

        void entry() throws IOException {
            if (++entries > MAX_ENTRIES || SystemClock.elapsedRealtime() >= deadline) {
                throw new IOException("Snapshot entry limit or deadline exceeded");
            }
        }

        void copy(InputStream input, OutputStream output) throws IOException {
            byte[] buffer = new byte[32 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                bytes += read;
                if (bytes > MAX_BYTES || SystemClock.elapsedRealtime() >= deadline) {
                    throw new IOException("Snapshot size limit or deadline exceeded");
                }
                output.write(buffer, 0, read);
            }
        }
    }
}
