package top.niunaijun.blackbox.gms;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

import java.io.FileDescriptor;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;

/**
 * Proxies host GMS {@code IGmsServiceBroker.getService} (tx 46) to rewrite SafeParcelable
 * field 4 (callingPackage) and field 7 (extraArgs Bundle) and short-circuit service 91.
 */
public final class GmsServiceBrokerProxy extends Binder {
    public static final String DESCRIPTOR = "com.google.android.gms.common.internal.IGmsServiceBroker";
    public static final int TRANSACTION_GET_SERVICE = 46;
    private static final int SAFEPARCEL_MAGIC = 0x4F45;

    private final IBinder mBase;
    private final String mGuestPackage;
    private final int mUserId;

    private GmsServiceBrokerProxy(IBinder base, String guestPackage, int userId) {
        this.mBase = base;
        this.mGuestPackage = (guestPackage != null && !guestPackage.isEmpty())
                ? guestPackage
                : BActivityThread.getAppPackageName();
        this.mUserId = userId;
    }

    public static IBinder wrap(IBinder base, String guestPackage, int userId) {
        if (base == null) {
            return null;
        }
        return (base instanceof GmsServiceBrokerProxy)
                ? base
                : new GmsServiceBrokerProxy(base, guestPackage, userId);
    }

    public static boolean isAuthService(int serviceId) {
        return serviceId == 1 || serviceId == 2 || serviceId == 16 || serviceId == 44
                || serviceId == 68 || serviceId == 87 || serviceId == 91 || serviceId == 131
                || serviceId == 172 || serviceId == 212 || serviceId == 219 || serviceId == 39
                || serviceId == 40 || serviceId == 223 || serviceId == 224;
    }

    private boolean handleGetService(Parcel data, Parcel reply, int flags) {
        int startPos = data.dataPosition();
        try {
            data.enforceInterface(DESCRIPTOR);
        } catch (Throwable ignored) {
        }
        IBinder callbacks = data.readStrongBinder();
        int hasRequest = data.readInt();
        if (hasRequest == 0) {
            try {
                data.setDataPosition(startPos);
                return mBase.transact(TRANSACTION_GET_SERVICE, data, reply, flags);
            } catch (Throwable ignored) {
                return false;
            }
        }

        int objHeader = data.readInt();
        boolean isSafeParcel = (objHeader & 0xFFFF) == SAFEPARCEL_MAGIC;
        int objLen = 0;
        if (isSafeParcel) {
            int compact = (objHeader >>> 16) & 0xFFFF;
            objLen = (compact == 0xFFFF) ? data.readInt() : compact;
        }
        int bodyStart = data.dataPosition();
        int objEnd = isSafeParcel
                ? Math.min(bodyStart + objLen, data.dataSize())
                : data.dataSize();

        int version = 1;
        int serviceId = 0;
        int gmsVersion = 0;
        String parsedCallingPkg = null;

        if (isSafeParcel) {
            while (data.dataPosition() < objEnd && data.dataPosition() < data.dataSize()) {
                int fHeader = data.readInt();
                int fId = fHeader & 0xFFFF;
                int fLen = (fHeader >>> 16) & 0xFFFF;
                if (fLen == 0xFFFF) {
                    fLen = data.readInt();
                }
                int fBodyStart = data.dataPosition();
                int fEnd = fBodyStart + fLen;
                if (fLen < 0 || fEnd > data.dataSize() || fEnd < fBodyStart) {
                    break;
                }
                if (fId == 1) {
                    version = data.readInt();
                } else if (fId == 2) {
                    serviceId = data.readInt();
                } else if (fId == 3) {
                    gmsVersion = data.readInt();
                } else if (fId == 4) {
                    parsedCallingPkg = data.readString();
                }
                data.setDataPosition(fEnd);
                if (data.dataPosition() <= fBodyStart && fLen > 0) {
                    break;
                }
            }
        } else {
            try {
                version = data.readInt();
                serviceId = data.readInt();
                gmsVersion = data.readInt();
                parsedCallingPkg = data.readString();
            } catch (Throwable ignored) {
            }
        }
        data.setDataPosition(bodyStart);

        String guestPkg = (mGuestPackage != null && !mGuestPackage.isEmpty())
                ? mGuestPackage
                : parsedCallingPkg;
        if (guestPkg == null || guestPkg.isEmpty()) {
            guestPkg = BActivityThread.getAppPackageName();
        }

        GmsCallbacksProxy cbProxy = new GmsCallbacksProxy(callbacks, serviceId, guestPkg, mUserId);
        if (serviceId == 91) {
            cbProxy.deliverVirtualService();
            if (reply != null) {
                reply.writeNoException();
            }
            return true;
        }

        String hostPkg = BlackBoxCore.getHostPkg();
        if (hostPkg == null || hostPkg.isEmpty()) {
            hostPkg = parsedCallingPkg;
        }

        Parcel out = Parcel.obtain();
        try {
            out.writeInterfaceToken(DESCRIPTOR);
            out.writeStrongBinder(cbProxy);
            out.writeInt(1);

            if (isSafeParcel) {
                out.writeInt(0xFFFF0000 | SAFEPARCEL_MAGIC);
                int outLenPos = out.dataPosition();
                out.writeInt(0);
                int outBodyStart = out.dataPosition();

                while (data.dataPosition() < objEnd && data.dataPosition() < data.dataSize()) {
                    int fHeader = data.readInt();
                    int fId = fHeader & 0xFFFF;
                    int rawLen = (fHeader >>> 16) & 0xFFFF;
                    boolean extended = rawLen == 0xFFFF;
                    int fLen = extended ? data.readInt() : rawLen;
                    int fBodyStart = data.dataPosition();
                    int fEnd = fBodyStart + fLen;
                    if (fLen < 0 || fEnd > data.dataSize() || fEnd < fBodyStart) {
                        break;
                    }

                    if (fId == 4) {
                        int fieldHeaderPos = out.dataPosition();
                        out.writeInt(0);
                        int fieldBodyStart = out.dataPosition();
                        out.writeString(hostPkg);
                        int fieldLen = out.dataPosition() - fieldBodyStart;
                        int fieldEnd = out.dataPosition();
                        out.setDataPosition(fieldHeaderPos);
                        if (fieldLen >= 0xFFFF) {
                            out.writeInt(0xFFFF0004);
                            out.writeInt(fieldLen);
                        } else {
                            out.writeInt((fieldLen << 16) | 4);
                        }
                        out.setDataPosition(fieldEnd);
                    } else if (fId == 7) {
                        Bundle extraArgs = null;
                        try {
                            extraArgs = Bundle.CREATOR.createFromParcel(data);
                        } catch (Throwable ignored) {
                        }
                        if (extraArgs == null) {
                            extraArgs = new Bundle();
                        }
                        extraArgs.putString("real_calling_package", guestPkg);
                        extraArgs.putString("calling_package", guestPkg);
                        extraArgs.putString("package_name", guestPkg);
                        extraArgs.putString("pkg", guestPkg);
                        String sha1 = GmsBridge.getSha1Fingerprint(guestPkg, mUserId);
                        if (sha1 != null) {
                            extraArgs.putString("sig", sha1);
                            extraArgs.putString("packageSignature", sha1);
                            extraArgs.putString("cert_hash", sha1);
                        }
                        int fieldHeaderPos = out.dataPosition();
                        out.writeInt(0);
                        int fieldBodyStart = out.dataPosition();
                        extraArgs.writeToParcel(out, 0);
                        int fieldLen = out.dataPosition() - fieldBodyStart;
                        int fieldEnd = out.dataPosition();
                        out.setDataPosition(fieldHeaderPos);
                        if (fieldLen >= 0xFFFF) {
                            out.writeInt(0xFFFF0007);
                            out.writeInt(fieldLen);
                        } else {
                            out.writeInt((fieldLen << 16) | 7);
                        }
                        out.setDataPosition(fieldEnd);
                    } else {
                        if (extended) {
                            out.writeInt(0xFFFF0000 | fId);
                            out.writeInt(fLen);
                        } else {
                            out.writeInt((fLen << 16) | fId);
                        }
                        out.appendFrom(data, fBodyStart, fLen);
                    }
                    data.setDataPosition(fEnd);
                    if (data.dataPosition() <= fBodyStart && fLen > 0) {
                        break;
                    }
                }
                int outBodyEnd = out.dataPosition();
                out.setDataPosition(outLenPos);
                out.writeInt(outBodyEnd - outBodyStart);
                out.setDataPosition(outBodyEnd);
            } else {
                out.writeInt(version);
                out.writeInt(serviceId);
                out.writeInt(gmsVersion);
                out.writeString(hostPkg);
                if (data.dataAvail() > 0) {
                    out.appendFrom(data, data.dataPosition(), data.dataAvail());
                }
            }

            boolean ok = mBase.transact(TRANSACTION_GET_SERVICE, out, reply, flags);
            if (reply != null && reply.dataSize() >= 4) {
                int rPos = reply.dataPosition();
                reply.setDataPosition(0);
                int exCode = reply.readInt();
                if (exCode != 0) {
                    reply.setDataPosition(0);
                    reply.setDataSize(0);
                    reply.writeNoException();
                    if (isAuthService(serviceId)) {
                        cbProxy.deliverVirtualService();
                    }
                } else {
                    reply.setDataPosition(rPos);
                }
            }
            return ok;
        } catch (Throwable ignored) {
            if (isAuthService(serviceId)) {
                cbProxy.deliverVirtualService();
            }
            if (reply != null) {
                try {
                    reply.setDataPosition(0);
                    reply.setDataSize(0);
                    reply.writeNoException();
                } catch (Throwable ignored2) {
                }
            }
            return true;
        } finally {
            out.recycle();
        }
    }

    @Override
    public void dump(FileDescriptor fd, String[] args) {
        try {
            mBase.dump(fd, args);
        } catch (RemoteException ignored) {
        }
    }

    @Override
    public void dumpAsync(FileDescriptor fd, String[] args) {
        try {
            mBase.dumpAsync(fd, args);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public String getInterfaceDescriptor() {
        try {
            return mBase.getInterfaceDescriptor();
        } catch (RemoteException ignored) {
            return DESCRIPTOR;
        }
    }

    @Override
    public boolean isBinderAlive() {
        return mBase.isBinderAlive();
    }

    @Override
    public void linkToDeath(DeathRecipient recipient, int flags) {
        try {
            mBase.linkToDeath(recipient, flags);
        } catch (RemoteException ignored) {
        }
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == TRANSACTION_GET_SERVICE) {
            return handleGetService(data, reply, flags);
        }
        return mBase.transact(code, data, reply, flags);
    }

    @Override
    public boolean pingBinder() {
        return mBase.pingBinder();
    }

    @Override
    public IInterface queryLocalInterface(String descriptor) {
        return null;
    }

    @Override
    public boolean unlinkToDeath(DeathRecipient recipient, int flags) {
        return mBase.unlinkToDeath(recipient, flags);
    }
}
