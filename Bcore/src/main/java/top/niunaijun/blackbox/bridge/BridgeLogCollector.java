package top.niunaijun.blackbox.bridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class BridgeLogCollector {
    private static final int MAX_LINES = 500;
    private static final int MAX_BYTES = 64 * 1024;
    private static final Pattern BRIEF_LINE = Pattern.compile("^([VDIWEFA])/([^(:]+)\\(\\s*\\d+\\):\\s?(.*)$");

    private static final class LogEntry {
        final long seq;
        final char level;
        final String tag;
        final String line;
        final int pid;
        final long guestGeneration;

        LogEntry(long seq, char level, String tag, String line, int pid, long guestGeneration) {
            this.seq = seq;
            this.level = level;
            this.tag = tag;
            this.line = line;
            this.pid = pid;
            this.guestGeneration = guestGeneration;
        }
    }

    private final ArrayDeque<LogEntry> buffer = new ArrayDeque<>();
    private final ArrayDeque<String> recentRaw = new ArrayDeque<>();
    private final Set<String> recentSet = new HashSet<>();
    private int bufferedBytes;
    private long nextSeq;
    private long dropped;
    private int activePid = -1;
    private Process activeProcess;
    private Thread readerThread;

    synchronized void attachPid(int pid, long guestGeneration) {
        if (pid <= 0 || pid == activePid) return;
        stopStreamLocked();
        activePid = pid;
        try {
            Process proc = new ProcessBuilder("logcat", "-v", "brief", "--pid=" + pid, "*:V").start();
            activeProcess = proc;
            Thread t = new Thread(() -> streamLoop(proc, pid, guestGeneration), "blackbox-logcat-" + pid);
            t.setDaemon(true);
            readerThread = t;
            t.start();
        } catch (Exception ignored) {
            activePid = -1;
        }
    }

    void flushPidOnDeath(int pid, long guestGeneration) {
        stopIfMatchingPid(pid);
        if (pid <= 0) return;
        Process proc = null;
        try {
            proc = new ProcessBuilder("logcat", "-d", "-t", "200", "--pid=" + pid, "-v", "brief", "*:V").start();
            final Process target = proc;
            FutureTask<Void> task = new FutureTask<>(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(target.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    char lastLevel = 'I';
                    int count = 0;
                    while (count++ < 250 && (line = reader.readLine()) != null) {
                        lastLevel = appendRawLine(line, pid, guestGeneration, lastLevel);
                    }
                }
                return null;
            });
            Thread t = new Thread(task, "blackbox-logcat-flush-" + pid);
            t.setDaemon(true);
            t.start();
            task.get(600, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        } finally {
            if (proc != null) proc.destroy();
        }
    }

    synchronized void reset() {
        stopStreamLocked();
        buffer.clear();
        recentRaw.clear();
        recentSet.clear();
        bufferedBytes = 0;
        nextSeq = 0;
        dropped = 0;
    }

    private synchronized void stopIfMatchingPid(int pid) {
        if (activePid == pid) {
            stopStreamLocked();
        }
    }

    private void stopStreamLocked() {
        activePid = -1;
        if (activeProcess != null) {
            try { activeProcess.destroy(); } catch (Exception ignored) {}
            activeProcess = null;
        }
        if (readerThread != null) {
            readerThread.interrupt();
            readerThread = null;
        }
    }

    private void streamLoop(Process proc, int pid, long guestGeneration) {
        char lastLevel = 'I';
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!Thread.currentThread().isInterrupted() && (line = reader.readLine()) != null) {
                lastLevel = appendRawLine(line, pid, guestGeneration, lastLevel);
            }
        } catch (Exception ignored) {
        } finally {
            proc.destroy();
        }
    }

    private synchronized char appendRawLine(String raw, int pid, long guestGeneration, char prevLevel) {
        if (raw == null) return prevLevel;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("--------- beginning of")) return prevLevel;
        if (trimmed.length() > 512) trimmed = trimmed.substring(0, 512);
        if (recentSet.contains(trimmed)) return prevLevel;

        recentRaw.addLast(trimmed);
        recentSet.add(trimmed);
        while (recentRaw.size() > 64) {
            recentSet.remove(recentRaw.removeFirst());
        }

        char level = prevLevel;
        String tag = "";
        Matcher m = BRIEF_LINE.matcher(trimmed);
        if (m.matches()) {
            level = m.group(1).charAt(0);
            tag = m.group(2).trim();
        }

        int lineBytes = trimmed.length() + 2;
        while (!buffer.isEmpty() && (buffer.size() >= MAX_LINES || bufferedBytes + lineBytes > MAX_BYTES)) {
            LogEntry evicted = buffer.removeFirst();
            bufferedBytes -= (evicted.line.length() + 2);
            dropped++;
        }
        buffer.addLast(new LogEntry(++nextSeq, level, tag, trimmed, pid, guestGeneration));
        bufferedBytes += lineBytes;
        return level;
    }

    synchronized JSONObject query(String minLevel, String tagFilter, int limit) throws Exception {
        int minRank = levelRank(minLevel == null || minLevel.isEmpty() ? 'W' : Character.toUpperCase(minLevel.charAt(0)));
        String filterLower = tagFilter == null ? "" : tagFilter.trim().toLowerCase(Locale.ROOT);
        int cap = Math.max(1, Math.min(250, limit));

        ArrayDeque<LogEntry> matched = new ArrayDeque<>();
        for (LogEntry entry : buffer) {
            if (levelRank(entry.level) < minRank) continue;
            if (!filterLower.isEmpty()) {
                boolean tagMatch = entry.tag.toLowerCase(Locale.ROOT).contains(filterLower);
                boolean lineMatch = entry.line.toLowerCase(Locale.ROOT).contains(filterLower);
                if (!tagMatch && !lineMatch) continue;
            }
            if (matched.size() >= cap) matched.removeFirst();
            matched.addLast(entry);
        }

        StringBuilder text = new StringBuilder();
        JSONArray entries = new JSONArray();
        for (LogEntry entry : matched) {
            if (text.length() > 0) text.append('\n');
            text.append(entry.line);
            entries.put(new JSONObject()
                    .put("seq", entry.seq)
                    .put("level", String.valueOf(entry.level))
                    .put("tag", entry.tag)
                    .put("pid", entry.pid)
                    .put("guest_generation", entry.guestGeneration)
                    .put("line", entry.line));
        }
        return new JSONObject()
                .put("logcat", text.toString())
                .put("entries", entries)
                .put("total_buffered", buffer.size())
                .put("dropped", dropped);
    }

    private static int levelRank(char level) {
        switch (level) {
            case 'V': return 1;
            case 'D': return 2;
            case 'I': return 3;
            case 'W': return 4;
            case 'E': return 5;
            case 'F': case 'A': return 6;
            default: return 3;
        }
    }
}
