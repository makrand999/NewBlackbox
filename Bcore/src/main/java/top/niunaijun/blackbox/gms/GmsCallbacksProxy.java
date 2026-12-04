package top.niunaijun.blackbox.gms;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * Wraps {@code IGmsCallbacks} passed to host GMS so auth-service errors fall back
 * to {@link GmsVirtualAuthService}.
 */
public final class GmsCallbacksProxy extends Binder {
    public static final String DESCRIPTOR = "com.google.android.gms.common.internal.IGmsCallbacks";
    public static final int TRANSACTION_ON_POST_INIT_COMPLETE = 1;
    public static final int TRANSACTION_ON_ACCOUNT_VALIDATION_COMPLETE = 2;
    public static final int TRANSACTION_ON_POST_INIT_COMPLETE_WITH_CONNECTION_INFO = 3;
    private static final int SERVICE_ID_MEASUREMENT = 93;
    private static final String DESCRIPTOR_MEASUREMENT = "com.google.android.gms.measurement.internal.IMeasurementService";

    private final String mCallingPackage;
    private final int mUserId;
    private final IBinder mOriginalCallbacks;
    private final int mServiceId;

    public GmsCallbacksProxy(IBinder originalCallbacks, int serviceId, String callingPackage, int userId) {
        this.mOriginalCallbacks = originalCallbacks;
        this.mServiceId = serviceId;
        this.mCallingPackage = callingPackage;
        this.mUserId = userId;
    }

    private void deliverToOriginalCallbacks(int txCode, int statusCode, IBinder service, Bundle connectionInfo) {
        if (mOriginalCallbacks == null) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(statusCode);
            data.writeStrongBinder(service);
            if (connectionInfo != null) {
                data.writeInt(1);
                connectionInfo.writeToParcel(data, 0);
            } else {
                data.writeInt(0);
            }
            mOriginalCallbacks.transact(txCode, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private boolean forwardTransaction(int code, Parcel data) {
        if (mOriginalCallbacks == null) {
            return false;
        }
        Parcel reply = Parcel.obtain();
        try {
            data.setDataPosition(0);
            mOriginalCallbacks.transact(code, data, reply, 0);
            reply.readException();
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            reply.recycle();
        }
    }

    private static final class MeasurementServiceProxy extends Binder {
        private final IBinder mBase;

        MeasurementServiceProxy(IBinder base) {
            mBase = base;
        }

        @Override
        public String getInterfaceDescriptor() {
            try {
                return mBase.getInterfaceDescriptor();
            } catch (RemoteException ignored) {
                return DESCRIPTOR_MEASUREMENT;
            }
        }

        @Override
        public boolean pingBinder() {
            return mBase.pingBinder();
        }

        @Override
        public boolean isBinderAlive() {
            return mBase.isBinderAlive();
        }

        @Override
        public android.os.IInterface queryLocalInterface(String descriptor) {
            return null;
        }

        @Override
        public void linkToDeath(DeathRecipient recipient, int flags) {
            try {
                mBase.linkToDeath(recipient, flags);
            } catch (RemoteException ignored) {
            }
        }

        @Override
        public boolean unlinkToDeath(DeathRecipient recipient, int flags) {
            return mBase.unlinkToDeath(recipient, flags);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            boolean ok = mBase.transact(code, data, reply, flags);
            if ((flags & FLAG_ONEWAY) == 0 && reply != null && reply.dataSize() >= 4) {
                int rPos = reply.dataPosition();
                reply.setDataPosition(0);
                int exCode = reply.readInt();
                if (exCode == -1) {
                    // Host GMS rejects virtual guest callingPackage names on UID mismatch.
                    reply.setDataPosition(0);
                    reply.setDataSize(0);
                    reply.writeNoException();
                } else {
                    reply.setDataPosition(rPos);
                }
            }
            return ok;
        }
    }

    private IBinder wrapServiceIfNeeded(IBinder service) {
        if (service == null || service instanceof MeasurementServiceProxy) {
            return service;
        }
        if (mServiceId == SERVICE_ID_MEASUREMENT) {
            return new MeasurementServiceProxy(service);
        }
        try {
            if (DESCRIPTOR_MEASUREMENT.equals(service.getInterfaceDescriptor())) {
                return new MeasurementServiceProxy(service);
            }
        } catch (Throwable ignored) {
        }
        return service;
    }

    private void handlePostInitComplete(int statusCode, IBinder service, Bundle connectionInfo) {
        IBinder wrapped = wrapServiceIfNeeded(service);
        if (statusCode == 0 && wrapped != null) {
            deliverToOriginalCallbacks(TRANSACTION_ON_POST_INIT_COMPLETE, statusCode, wrapped, connectionInfo);
        } else if (GmsServiceBrokerProxy.isAuthService(mServiceId)) {
            deliverVirtualService();
        } else {
            deliverToOriginalCallbacks(TRANSACTION_ON_POST_INIT_COMPLETE, statusCode, wrapped, connectionInfo);
        }
    }

    public void deliverVirtualService() {
        if (mServiceId == 91 || mServiceId == 1) {
            deliverToOriginalCallbacks(
                    TRANSACTION_ON_POST_INIT_COMPLETE,
                    0,
                    GmsVirtualAuthService.create(mServiceId, mCallingPackage, mUserId),
                    null);
        } else {
            deliverToOriginalCallbacks(TRANSACTION_ON_POST_INIT_COMPLETE, 10, null, null);
        }
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == TRANSACTION_ON_POST_INIT_COMPLETE) {
            data.enforceInterface(DESCRIPTOR);
            int statusCode = data.readInt();
            IBinder service = data.readStrongBinder();
            Bundle bundle = null;
            if (data.readInt() != 0) {
                try {
                    bundle = Bundle.CREATOR.createFromParcel(data);
                } catch (Throwable ignored) {
                }
            }
            handlePostInitComplete(statusCode, service, bundle);
            if (reply != null) {
                reply.writeNoException();
            }
            return true;
        }
        if (code != TRANSACTION_ON_POST_INIT_COMPLETE_WITH_CONNECTION_INFO) {
            return forwardTransaction(code, data);
        }
        data.enforceInterface(DESCRIPTOR);
        int statusCode = data.readInt();
        IBinder service = data.readStrongBinder();
        if (statusCode != 0 || service == null) {
            handlePostInitComplete(statusCode, service, null);
        } else {
            IBinder wrapped = wrapServiceIfNeeded(service);
            if (wrapped != service && mOriginalCallbacks != null) {
                Parcel out = Parcel.obtain();
                Parcel outReply = Parcel.obtain();
                try {
                    out.writeInterfaceToken(DESCRIPTOR);
                    out.writeInt(statusCode);
                    out.writeStrongBinder(wrapped);
                    if (data.dataAvail() > 0) {
                        out.appendFrom(data, data.dataPosition(), data.dataAvail());
                    }
                    mOriginalCallbacks.transact(TRANSACTION_ON_POST_INIT_COMPLETE_WITH_CONNECTION_INFO, out, outReply, 0);
                    outReply.readException();
                } catch (Throwable ignored) {
                } finally {
                    outReply.recycle();
                    out.recycle();
                }
            } else {
                forwardTransaction(code, data);
            }
        }
        if (reply != null) {
            reply.writeNoException();
        }
        return true;
    }
}
