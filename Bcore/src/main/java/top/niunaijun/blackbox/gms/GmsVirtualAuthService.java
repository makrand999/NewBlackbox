package top.niunaijun.blackbox.gms;

import android.accounts.Account;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;

/**
 * In-process virtual GMS service implementation for GoogleSignIn (serviceId 91),
 * SignIn (44/131), Auth (16/172), and Common (1).
 */
public final class GmsVirtualAuthService extends Binder {
    public static final String DESCRIPTOR_ACCOUNT_ACCESSOR = "com.google.android.gms.common.internal.IAccountAccessor";
    public static final String DESCRIPTOR_AUTH = "com.google.android.gms.auth.api.internal.IAuthService";
    public static final String DESCRIPTOR_COMMON = "com.google.android.gms.common.internal.service.ICommonService";
    public static final String DESCRIPTOR_CREDENTIALS = "com.google.android.gms.auth.api.credentials.internal.ICredentialsService";
    public static final String DESCRIPTOR_GOOGLE_SIGN_IN = "com.google.android.gms.auth.api.signin.internal.ISignInService";
    public static final String DESCRIPTOR_GOOGLE_SIGN_IN_CALLBACKS = "com.google.android.gms.auth.api.signin.internal.ISignInCallbacks";
    public static final String DESCRIPTOR_SIGN_IN = "com.google.android.gms.signin.internal.ISignInService";
    public static final String DESCRIPTOR_SIGN_IN_CALLBACKS = "com.google.android.gms.signin.internal.ISignInCallbacks";

    private final String mCallingPackage;
    private final int mUserId;
    private final int mServiceId;

    public static final class AccountAccessorStub extends Binder {
        private final Account mAccount;

        public AccountAccessorStub(Account account) {
            this.mAccount = account;
            attachInterface(null, DESCRIPTOR_ACCOUNT_ACCESSOR);
        }

        @Override
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code != 2) {
                return super.onTransact(code, data, reply, flags);
            }
            if (reply != null) {
                reply.writeNoException();
                if (mAccount != null) {
                    reply.writeInt(1);
                    mAccount.writeToParcel(reply, 0);
                } else {
                    reply.writeInt(0);
                }
            }
            return true;
        }
    }

    private GmsVirtualAuthService(int serviceId, String callingPackage, int userId) {
        this.mServiceId = serviceId;
        this.mCallingPackage = callingPackage;
        this.mUserId = userId;
        attachInterface(null, getDescriptorForService(serviceId));
    }

    public static IBinder create(int serviceId, String callingPackage, int userId) {
        if (serviceId == 91 || serviceId == 1) {
            return new GmsVirtualAuthService(serviceId, callingPackage, userId);
        }
        throw new IllegalArgumentException("Unsupported virtual GMS service: " + serviceId);
    }

    private static String getDescriptorForService(int serviceId) {
        switch (serviceId) {
            case 16:
            case 172:
                return DESCRIPTOR_AUTH;
            case 40:
            case 68:
                return DESCRIPTOR_CREDENTIALS;
            case 44:
            case 131:
                return DESCRIPTOR_SIGN_IN;
            case 91:
                return DESCRIPTOR_GOOGLE_SIGN_IN;
            default:
                return DESCRIPTOR_COMMON;
        }
    }

    private boolean handleAuthTransaction(Parcel reply) {
        if (reply != null) {
            reply.writeNoException();
            Bundle bundle = new Bundle();
            bundle.putString("Error", "ServiceUnavailable");
            bundle.putInt("errorCode", 6);
            bundle.putString("errorMessage", "Google authorization service is unavailable");
            reply.writeInt(1);
            bundle.writeToParcel(reply, 0);
        }
        return true;
    }

    private boolean handleCommonTransaction(Parcel data, Parcel reply) {
        try {
            data.enforceInterface(DESCRIPTOR_COMMON);
            IBinder callbacks = data.readStrongBinder();
            if (callbacks != null) {
                Parcel cbData = Parcel.obtain();
                Parcel cbReply = Parcel.obtain();
                try {
                    cbData.writeInterfaceToken("com.google.android.gms.common.internal.service.ICommonCallbacks");
                    cbData.writeInt(0);
                    callbacks.transact(1, cbData, cbReply, 0);
                    cbReply.readException();
                } catch (Throwable ignored) {
                } finally {
                    cbReply.recycle();
                    cbData.recycle();
                }
            }
        } catch (Throwable ignored) {
        }
        if (reply != null) {
            reply.writeNoException();
        }
        return true;
    }

    private boolean handleGoogleSignInTransaction(int code, Parcel data, Parcel reply) {
        try {
            data.enforceInterface(DESCRIPTOR_GOOGLE_SIGN_IN);
        } catch (Throwable ignored) {
        }
        if (code == 101) {
            IBinder callbacks = data.readStrongBinder();
            GmsSignInParcelCodec.Options options = null;
            try {
                if (data.readInt() != 0) {
                    options = GmsSignInParcelCodec.readOptions(data);
                }
            } catch (Exception ignored) {
            }
            Parcelable cachedAccount = options == null
                    ? null
                    : GmsBridge.loadCachedGoogleSignInAccount(mCallingPackage, mUserId, options);
            Parcel cbData = Parcel.obtain();
            Parcel cbReply = Parcel.obtain();
            try {
                cbData.writeInterfaceToken(DESCRIPTOR_GOOGLE_SIGN_IN_CALLBACKS);
                if (cachedAccount != null) {
                    cbData.writeInt(1);
                    cachedAccount.writeToParcel(cbData, 0);
                    writeStatusArg(cbData, 0, null);
                } else {
                    cbData.writeInt(0);
                    writeStatusArg(cbData, 4, "SIGN_IN_REQUIRED");
                }
                if (callbacks != null) {
                    callbacks.transact(101, cbData, cbReply, 0);
                    cbReply.readException();
                }
            } catch (Throwable ignored) {
            } finally {
                cbReply.recycle();
                cbData.recycle();
            }
            if (reply != null) {
                reply.writeNoException();
            }
            return true;
        }
        if (code == 102 || code == 103) {
            IBinder callbacks = data.readStrongBinder();
            GmsBridge.clearCachedGoogleSignInAccount(mCallingPackage, mUserId);
            Parcel cbData = Parcel.obtain();
            Parcel cbReply = Parcel.obtain();
            try {
                cbData.writeInterfaceToken(DESCRIPTOR_GOOGLE_SIGN_IN_CALLBACKS);
                writeStatusArg(cbData, 0, null);
                if (callbacks != null) {
                    callbacks.transact(code, cbData, cbReply, 0);
                    cbReply.readException();
                }
            } catch (Throwable ignored) {
            } finally {
                cbReply.recycle();
                cbData.recycle();
            }
            if (reply != null) {
                reply.writeNoException();
            }
            return true;
        }
        if (reply != null) {
            reply.writeNoException();
        }
        return true;
    }

    private void writeStatusArg(Parcel out, int code, String message) {
        Parcelable status = GmsBridge.createStatus(code, message, mCallingPackage, mUserId);
        out.writeInt(1);
        if (status != null) {
            status.writeToParcel(out, 0);
        } else {
            GmsBridge.writeSafeParcelStatus(out, code, message);
        }
    }

    private boolean handleSignInTransaction(int code, Parcel data, Parcel reply) {
        if (code == 12) {
            try {
                data.enforceInterface(DESCRIPTOR_SIGN_IN);
                if (data.readInt() != 0) {
                    int header = data.readInt();
                    data.setDataPosition((data.dataPosition() + (header >> 16)) - 4);
                }
                sendSignInResponse(data.readStrongBinder());
            } catch (Throwable ignored) {
            }
        }
        if (reply != null) {
            reply.writeNoException();
        }
        return true;
    }

    private void sendSignInResponse(IBinder callbacks) {
        if (callbacks == null) {
            return;
        }
        Account[] accounts = GmsBridge.getRealGoogleAccounts(null);
        Account account = (accounts != null && accounts.length > 0)
                ? accounts[0]
                : new Account("user@gmail.com", GmsBridge.GOOGLE_ACCOUNT_TYPE);
        Parcel cbData = Parcel.obtain();
        Parcel cbReply = Parcel.obtain();
        try {
            cbData.writeInterfaceToken(DESCRIPTOR_SIGN_IN_CALLBACKS);
            int objStart = cbData.dataPosition();
            cbData.writeInt(0xFFFF);
            cbData.writeInt(262145);
            cbData.writeInt(1);
            cbData.writeInt(2);
            cbData.writeInt(262145);
            cbData.writeInt(1);
            cbData.writeInt(262146);
            cbData.writeInt(0);
            cbData.writeInt(3);
            cbData.writeInt(0);
            cbData.writeInt(4);
            cbData.writeInt(0);
            cbData.writeInt(3);
            cbData.writeInt(262145);
            cbData.writeInt(1);
            AccountAccessorStub accessor = new AccountAccessorStub(account);
            cbData.writeInt(2);
            cbData.writeStrongBinder(accessor);
            cbData.writeInt(3);
            cbData.writeInt(262145);
            cbData.writeInt(1);
            cbData.writeInt(262146);
            cbData.writeInt(0);
            cbData.writeInt(262148);
            cbData.writeInt(1);
            cbData.writeInt(262149);
            cbData.writeInt(1);
            int objEnd = cbData.dataPosition();
            cbData.setDataPosition(objStart);
            cbData.writeInt(((objEnd - objStart) << 16) | 0xFFFF);
            cbData.setDataPosition(objEnd);
            try {
                callbacks.transact(8, cbData, cbReply, 0);
                cbReply.readException();
            } catch (Throwable ignored) {
                cbData.setDataPosition(0);
                cbData.writeInterfaceToken(DESCRIPTOR_SIGN_IN_CALLBACKS);
                callbacks.transact(1, cbData, cbReply, 0);
            }
        } catch (Throwable ignored) {
        } finally {
            cbReply.recycle();
            cbData.recycle();
        }
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == INTERFACE_TRANSACTION) {
            return super.onTransact(code, data, reply, flags);
        }
        if (mServiceId == 91) {
            return handleGoogleSignInTransaction(code, data, reply);
        }
        if (mServiceId == 44 || mServiceId == 131) {
            return handleSignInTransaction(code, data, reply);
        }
        if (mServiceId == 16 || mServiceId == 172) {
            return handleAuthTransaction(reply);
        }
        if (mServiceId == 1) {
            return handleCommonTransaction(data, reply);
        }
        if (reply != null) {
            reply.writeNoException();
        }
        return true;
    }
}
