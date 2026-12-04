package top.niunaijun.blackbox.gms.embedded;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal protobuf & form-urlencoded codec for Google checkin and /auth endpoints.
 */
public final class MicroGAuthProtocol {
    public static final int GMS_VERSION = 263663000;
    public static final String GOOGLE_CERT = "38918a453d07199354f8b19af05ec6562ced5788";
    public static final String GOOGLE_PACKAGE = "com.google.android.gms";

    public static final class Field {
        public final byte[] bytes;
        public final int id;
        public final long number;

        private Field(int id, long number, byte[] bytes) {
            this.id = id;
            this.number = number;
            this.bytes = bytes;
        }

        public String text() {
            return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        }
    }

    public static final class Proto {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        private void varint(long val) {
            while ((val & -128L) != 0L) {
                out.write(((int) (val & 127L)) | 128);
                val >>>= 7;
            }
            out.write((int) val);
        }

        public Proto bytes(int fieldId, byte[] data) {
            varint(((long) fieldId << 3) | 2L);
            varint(data.length);
            out.write(data, 0, data.length);
            return this;
        }

        public byte[] encode() {
            return out.toByteArray();
        }

        public Proto fixed64(int fieldId, long val) {
            varint(((long) fieldId << 3) | 1L);
            for (int i = 0; i < 8; i++) {
                out.write((int) ((val >>> (i * 8)) & 255L));
            }
            return this;
        }

        public Proto number(int fieldId, long val) {
            varint((long) fieldId << 3);
            varint(val);
            return this;
        }

        public Proto string(int fieldId, String value) {
            if (value != null) {
                bytes(fieldId, value.getBytes(StandardCharsets.UTF_8));
            }
            return this;
        }
    }

    private MicroGAuthProtocol() {
    }

    public static Map<String, String> authFields(
            String androidId,
            String email,
            String token,
            String service,
            String appPkg,
            String clientSig) {
        LinkedHashMap<String, String> fields = new LinkedHashMap<>();
        fields.put("accountType", "HOSTED_OR_GOOGLE");
        fields.put("source", "android");
        fields.put("app", appPkg);
        fields.put("client_sig", clientSig);
        fields.put("callerPkg", GOOGLE_PACKAGE);
        fields.put("callerSig", GOOGLE_CERT);
        fields.put("is_called_from_account_manager", "1");
        fields.put("_opt_is_called_from_account_manager", "1");
        fields.put("androidId", androidId);
        fields.put("Email", email);
        fields.put("Token", token);
        fields.put("service", service);
        fields.put("google_play_services_version", String.valueOf(GMS_VERSION));
        fields.put("get_accountid", "1");
        return fields;
    }

    public static List<Field> decode(byte[] data) throws IOException {
        if (data.length > 4194304) {
            throw new IOException("Google protocol message too large");
        }
        ArrayList<Field> fields = new ArrayList<>();
        int[] offset = {0};
        while (offset[0] < data.length) {
            long tag = varint(data, offset);
            int id = (int) (tag >>> 3);
            int wireType = (int) (tag & 7L);
            if (id <= 0) {
                throw new IOException("Invalid protobuf field");
            }
            byte[] payload = null;
            long num = 0;
            if (wireType == 0) {
                num = varint(data, offset);
            } else if (wireType == 1 || wireType == 5) {
                int len = wireType == 1 ? 8 : 4;
                if (len > data.length - offset[0]) {
                    throw new IOException("Truncated protobuf number");
                }
                for (int i = 0; i < len; i++) {
                    num |= (data[offset[0]++] & 255L) << (i * 8);
                }
            } else if (wireType == 2) {
                long len = varint(data, offset);
                if (len < 0 || len > data.length - offset[0]) {
                    throw new IOException("Invalid protobuf length");
                }
                int intLen = (int) len;
                payload = Arrays.copyOfRange(data, offset[0], offset[0] + intLen);
                offset[0] += intLen;
            } else {
                throw new IOException("Unsupported protobuf wire type");
            }
            fields.add(new Field(id, num, payload));
        }
        return fields;
    }

    public static byte[] form(Map<String, String> fields) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            if (entry.getValue() != null) {
                if (sb.length() != 0) {
                    sb.append('&');
                }
                sb.append(URLEncoder.encode(entry.getKey(), "UTF-8"));
                sb.append('=');
                sb.append(URLEncoder.encode(entry.getValue(), "UTF-8"));
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static Map<String, String> response(byte[] body) throws IOException {
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        for (String line : new String(body, StandardCharsets.UTF_8).split("\n")) {
            if (!line.trim().isEmpty()) {
                int idx = line.indexOf('=');
                if (idx <= 0) {
                    throw new IOException("Malformed Google authentication response");
                }
                map.put(line.substring(0, idx).trim(), line.substring(idx + 1).trim());
            }
        }
        return map;
    }

    private static long varint(byte[] data, int[] offset) throws IOException {
        long result = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            int idx = offset[0];
            if (idx >= data.length) {
                throw new IOException("Truncated protobuf varint");
            }
            offset[0] = idx + 1;
            byte b = data[idx];
            if (shift == 63 && (b & 0xFE) != 0) {
                throw new IOException("Overflowing protobuf varint");
            }
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
        }
        throw new IOException("Invalid protobuf varint");
    }
}
