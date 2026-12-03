package top.niunaijun.blackbox.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class GuestAnrTrace {
    private static final int MAX_INPUT_CHARS = 128 * 1024;
    private static final int MAX_OUTPUT_CHARS = 12 * 1024;
    private static final Pattern PROCESS = Pattern.compile("^----- pid (\\d+) at ", Pattern.MULTILINE);
    private static final Pattern PROCESS_END = Pattern.compile("^----- end \\d+ -----", Pattern.MULTILINE);
    private static final Pattern MAIN_THREAD = Pattern.compile("^\\\"main\\\"\\s", Pattern.MULTILINE);
    private static final Pattern THREAD = Pattern.compile("^\\\"[^\\\"\\r\\n]+\\\"\\s", Pattern.MULTILINE);

    private GuestAnrTrace() {}

    static String mainThread(InputStream input, int pid) throws IOException {
        StringBuilder text = new StringBuilder();
        try (InputStreamReader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            char[] chunk = new char[2048];
            while (text.length() < MAX_INPUT_CHARS) {
                int read = reader.read(chunk, 0, Math.min(chunk.length, MAX_INPUT_CHARS - text.length()));
                if (read < 0) break;
                text.append(chunk, 0, read);
            }
        }

        int begin = 0;
        int end = text.length();
        Matcher process = PROCESS.matcher(text);
        if (process.find()) {
            String expected = Integer.toString(pid);
            while (!expected.equals(process.group(1))) {
                if (!process.find()) return "";
            }
            begin = process.end();
            if (process.find()) end = process.start();
        }
        Matcher processEnd = PROCESS_END.matcher(text).region(begin, end);
        if (processEnd.find()) end = processEnd.start();
        Matcher main = MAIN_THREAD.matcher(text).region(begin, end);
        if (!main.find()) return "";

        Matcher nextThread = THREAD.matcher(text).region(main.end(), end);
        if (nextThread.find()) end = nextThread.start();
        return text.substring(main.start(), Math.min(end, main.start() + MAX_OUTPUT_CHARS)).trim();
    }
}
