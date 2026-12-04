package top.niunaijun.blackbox.bridge.hooks;

import android.os.IBinder;
import android.os.Parcel;

/**
 * Binder {@link Parcel} helpers for SafeParcelable rewriting (such as GMS
 * {@code IGmsServiceBroker.getService(IGmsCallbacks, GetServiceRequest)}) without calling
 * {@link Parcel#marshall()}, so strong {@link IBinder} references are preserved via
 * {@link Parcel#appendFrom(Parcel, int, int)}.
 */
public final class SafeParcelRewriter {
    public static final int SAFEPARCEL_OBJECT_MAGIC = 20293; // 0x4F45
    public static final int GMS_GET_SERVICE_TX_CODE = 46;
    public static final String GMS_BROKER_DESCRIPTOR = "com.google.android.gms.common.internal.IGmsServiceBroker";
    public static final int GMS_CALLING_PACKAGE_FIELD_ID = 4;

    private SafeParcelRewriter() {}

    /**
     * Extracts the 16-bit SafeParcelable field ID from a header word.
     */
    public static int fieldId(int header) {
        return header & 0xFFFF;
    }

    /**
     * Returns {@code true} when a SafeParcelable header uses the 32-bit extended length word
     * immediately following the header.
     */
    public static boolean hasExtendedLength(int header) {
        return (header & 0xFFFF0000) == 0xFFFF0000;
    }

    /**
     * Extracts the inline 16-bit length from a compact SafeParcelable header word.
     */
    public static int compactLength(int header) {
        return (header >>> 16) & 0xFFFF;
    }

    /**
     * Builds an extended-length SafeParcelable header word for {@code id}.
     */
    public static int extendedHeader(int id) {
        return 0xFFFF0000 | (id & 0xFFFF);
    }

    /**
     * Rewrites a String field inside a GMS {@code IGmsServiceBroker.getService} transaction
     * {@link Parcel}. Returns a newly obtained {@link Parcel} if rewritten (caller must recycle),
     * or {@code null} if no rewrite was needed or the parcel did not match the expected layout.
     */
    public static Parcel rewriteGmsGetServiceStringField(
            Parcel data,
            String expectedDescriptor,
            int targetFieldId,
            String matchValue,
            String replacementValue) {
        if (data == null || replacementValue == null) return null;
        int savedPos = data.dataPosition();
        Parcel out = null;
        try {
            data.setDataPosition(0);
            String descriptor = expectedDescriptor != null && !expectedDescriptor.isEmpty()
                    ? expectedDescriptor
                    : GMS_BROKER_DESCRIPTOR;
            data.enforceInterface(descriptor);
            IBinder callbacks = data.readStrongBinder();
            int hasRequest = data.readInt();
            if (hasRequest != 1) {
                return null;
            }

            int objHeader = data.readInt();
            if (fieldId(objHeader) != SAFEPARCEL_OBJECT_MAGIC) {
                return null;
            }
            int objLen = hasExtendedLength(objHeader) ? data.readInt() : compactLength(objHeader);
            int objBodyStart = data.dataPosition();
            int objEnd = objBodyStart + objLen;
            if (objLen < 0 || objEnd > data.dataSize()) {
                return null;
            }

            out = Parcel.obtain();
            out.writeInterfaceToken(descriptor);
            out.writeStrongBinder(callbacks);
            out.writeInt(1);

            out.writeInt(extendedHeader(SAFEPARCEL_OBJECT_MAGIC));
            int outObjLenPos = out.dataPosition();
            out.writeInt(0);
            int outObjBodyStart = out.dataPosition();

            boolean modified = false;
            while (data.dataPosition() < objEnd) {
                int fieldStart = data.dataPosition();
                int fHeader = data.readInt();
                int fId = fieldId(fHeader);
                int fLen = hasExtendedLength(fHeader) ? data.readInt() : compactLength(fHeader);
                int fBodyStart = data.dataPosition();
                int fEnd = fBodyStart + fLen;
                if (fLen < 0 || fEnd > objEnd) {
                    out.recycle();
                    return null;
                }

                if (fId == targetFieldId) {
                    String current = data.readString();
                    boolean matches = current != null && (matchValue == null || matchValue.isEmpty()
                            || matchValue.equals(current)) && !replacementValue.equals(current);
                    if (matches) {
                        out.writeInt(extendedHeader(fId));
                        int fLenPos = out.dataPosition();
                        out.writeInt(0);
                        int outFieldBodyStart = out.dataPosition();
                        out.writeString(replacementValue);
                        int outFieldBodyEnd = out.dataPosition();
                        out.setDataPosition(fLenPos);
                        out.writeInt(outFieldBodyEnd - outFieldBodyStart);
                        out.setDataPosition(outFieldBodyEnd);
                        modified = true;
                    } else {
                        out.appendFrom(data, fieldStart, fEnd - fieldStart);
                    }
                    data.setDataPosition(fEnd);
                } else {
                    out.appendFrom(data, fieldStart, fEnd - fieldStart);
                    data.setDataPosition(fEnd);
                }
            }

            if (!modified) {
                out.recycle();
                return null;
            }

            int outObjBodyEnd = out.dataPosition();
            out.setDataPosition(outObjLenPos);
            out.writeInt(outObjBodyEnd - outObjBodyStart);
            out.setDataPosition(outObjBodyEnd);

            if (objEnd < data.dataSize()) {
                out.appendFrom(data, objEnd, data.dataSize() - objEnd);
            }
            out.setDataPosition(0);
            return out;
        } catch (Throwable ignored) {
            if (out != null) {
                out.recycle();
            }
            return null;
        } finally {
            data.setDataPosition(savedPos);
        }
    }

    /**
     * Checks whether a Binder reply {@link Parcel} begins with a serialized
     * {@link SecurityException} (exception code {@code -1}, Android {@code Parcel.EX_SECURITY}).
     * Always restores the reply's data position.
     */
    public static String peekReplySecurityException(Parcel reply) {
        if (reply == null || reply.dataSize() < 4) return null;
        int savedPos = reply.dataPosition();
        try {
            reply.setDataPosition(0);
            int code = reply.readInt();
            if (code == -1) { // Parcel.EX_SECURITY
                String msg = reply.readString();
                return msg == null ? "SecurityException" : msg;
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            reply.setDataPosition(savedPos);
        }
    }

    /**
     * Clears an exception reply {@link Parcel} and replaces it with {@code writeNoException()}.
     */
    public static void clearReplyException(Parcel reply) {
        if (reply == null) return;
        reply.setDataPosition(0);
        reply.setDataSize(0);
        reply.writeNoException();
        reply.setDataPosition(0);
    }
}
