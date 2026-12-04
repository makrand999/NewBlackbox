package top.niunaijun.blackbox.gms;

import android.accounts.Account;
import android.net.Uri;
import android.os.Parcel;
import android.os.Parcelable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * SafeParcelable codec for GoogleSignInAccount, SignInAccount, GoogleSignInOptions, and Status
 * using the guest app's own GMS SDK classes.
 */
public final class GmsSignInParcelCodec {
    private static final int OBJECT_HEADER = 20293;
    private static final int FIELD_MASK = 0xFFFF;

    public static final class Options {
        public Account account;
        public boolean forceCodeForRefreshToken;
        public boolean idTokenRequested;
        public final List<String> scopes = new ArrayList<>();
        public boolean serverAuthCodeRequested;
        public String serverClientId;
    }

    private GmsSignInParcelCodec() {
    }

    private static int begin(Parcel parcel, int id) {
        parcel.writeInt(id | 0xFFFF0000);
        parcel.writeInt(0);
        return parcel.dataPosition();
    }

    private static void end(Parcel parcel, int start) {
        int end = parcel.dataPosition();
        parcel.setDataPosition(start - 4);
        parcel.writeInt(end - start);
        parcel.setDataPosition(end);
    }

    private static void integer(Parcel parcel, int id, int value) {
        parcel.writeInt(id | (4 << 16));
        parcel.writeInt(value);
    }

    private static void string(Parcel parcel, int id, String value) {
        if (value == null) {
            return;
        }
        int start = begin(parcel, id);
        parcel.writeString(value);
        end(parcel, start);
    }

    private static Parcelable create(Class<?> cls, Parcel parcel) throws Exception {
        Field creatorField = cls.getField("CREATOR");
        creatorField.setAccessible(true);
        Parcelable.Creator<?> creator = (Parcelable.Creator<?>) creatorField.get(null);
        parcel.setDataPosition(0);
        return (Parcelable) creator.createFromParcel(parcel);
    }

    private static int fieldEnd(Parcel parcel, int header, int limit) {
        int len = (header >>> 16) & FIELD_MASK;
        if (len == FIELD_MASK) {
            if (limit - parcel.dataPosition() < 4) {
                throw new IllegalArgumentException("Truncated field size");
            }
            len = parcel.readInt();
        }
        int pos = parcel.dataPosition();
        if (len < 0 || len > limit - pos) {
            throw new IllegalArgumentException("Invalid SafeParcelable field size");
        }
        return pos + len;
    }

    private static int objectEnd(Parcel parcel, int limit) {
        if (limit - parcel.dataPosition() < 8) {
            throw new IllegalArgumentException("Truncated SafeParcelable");
        }
        int header = parcel.readInt();
        if ((header & FIELD_MASK) == OBJECT_HEADER) {
            return fieldEnd(parcel, header, limit);
        }
        throw new IllegalArgumentException("Invalid SafeParcelable header");
    }

    public static Parcelable googleAccount(
            Class<?> cls,
            String id,
            String idToken,
            String email,
            String displayName,
            String givenName,
            String familyName,
            Uri photoUrl,
            String serverAuthCode,
            long expirationTimeSeconds,
            String obfuscatedId,
            List<?> grantedScopes) throws Exception {
        Parcel parcel = Parcel.obtain();
        try {
            int root = begin(parcel, OBJECT_HEADER);
            integer(parcel, 1, 3);
            string(parcel, 2, id);
            string(parcel, 3, idToken);
            string(parcel, 4, email);
            string(parcel, 5, displayName);
            if (photoUrl != null) {
                int uriStart = begin(parcel, 6);
                photoUrl.writeToParcel(parcel, 0);
                end(parcel, uriStart);
            }
            string(parcel, 7, serverAuthCode);
            parcel.writeInt(8 | (8 << 16));
            parcel.writeLong(expirationTimeSeconds);
            string(parcel, 9, obfuscatedId);
            int scopesStart = begin(parcel, 10);
            int count = grantedScopes != null ? grantedScopes.size() : 0;
            parcel.writeInt(count);
            if (grantedScopes != null) {
                for (Object scope : grantedScopes) {
                    parcel.writeInt(1);
                    int scopeObj = begin(parcel, OBJECT_HEADER);
                    integer(parcel, 1, 1);
                    string(parcel, 2, String.valueOf(scope));
                    end(parcel, scopeObj);
                }
            }
            end(parcel, scopesStart);
            string(parcel, 11, givenName);
            string(parcel, 12, familyName);
            end(parcel, root);
            return create(cls, parcel);
        } finally {
            parcel.recycle();
        }
    }

    public static Parcelable signInAccount(
            Class<?> cls, String email, Parcelable googleSignInAccount, String userId) throws Exception {
        Parcel parcel = Parcel.obtain();
        try {
            int root = begin(parcel, OBJECT_HEADER);
            string(parcel, 4, email);
            int accStart = begin(parcel, 7);
            googleSignInAccount.writeToParcel(parcel, 0);
            end(parcel, accStart);
            string(parcel, 8, userId);
            end(parcel, root);
            return create(cls, parcel);
        } finally {
            parcel.recycle();
        }
    }

    public static Parcelable status(Class<?> cls, int statusCode, String statusMessage) throws Exception {
        Parcel parcel = Parcel.obtain();
        try {
            GmsBridge.writeSafeParcelStatus(parcel, statusCode, statusMessage);
            return create(cls, parcel);
        } finally {
            parcel.recycle();
        }
    }

    public static Options readOptions(Parcelable parcelable, boolean isSignInConfiguration) {
        Parcel parcel = Parcel.obtain();
        try {
            parcelable.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            if (!isSignInConfiguration) {
                return readOptions(parcel, parcel.dataSize());
            }
            int end = objectEnd(parcel, parcel.dataSize());
            while (parcel.dataPosition() < end) {
                int header = parcel.readInt();
                int fEnd = fieldEnd(parcel, header, end);
                if ((header & FIELD_MASK) == 5 && parcel.dataPosition() < fEnd) {
                    return readOptions(parcel, fEnd);
                }
                parcel.setDataPosition(fEnd);
            }
            throw new IllegalArgumentException("Sign-in configuration has no options");
        } finally {
            parcel.recycle();
        }
    }

    public static Options readOptions(Parcel parcel) {
        return readOptions(parcel, parcel.dataSize());
    }

    private static Options readOptions(Parcel parcel, int limit) {
        Options options = new Options();
        int end = objectEnd(parcel, limit);
        while (parcel.dataPosition() < end) {
            int header = parcel.readInt();
            int fEnd = fieldEnd(parcel, header, end);
            if (parcel.dataPosition() < fEnd) {
                switch (header & FIELD_MASK) {
                    case 2: {
                        int count = parcel.readInt();
                        if (count < 0 || count > (fEnd - parcel.dataPosition()) / 4) {
                            throw new IllegalArgumentException("Invalid sign-in scope count");
                        }
                        for (int i = 0; i < count; i++) {
                            if (parcel.readInt() != 0) {
                                int scopeEnd = objectEnd(parcel, fEnd);
                                while (parcel.dataPosition() < scopeEnd) {
                                    int sHeader = parcel.readInt();
                                    int sEnd = fieldEnd(parcel, sHeader, scopeEnd);
                                    if ((sHeader & FIELD_MASK) == 2 && parcel.dataPosition() < sEnd) {
                                        String scopeUri = parcel.readString();
                                        if (scopeUri != null && !options.scopes.contains(scopeUri)) {
                                            options.scopes.add(scopeUri);
                                        }
                                    }
                                    if (parcel.dataPosition() <= sEnd) {
                                        parcel.setDataPosition(sEnd);
                                    } else {
                                        throw new IllegalArgumentException("Invalid scope field");
                                    }
                                }
                            }
                        }
                        break;
                    }
                    case 3:
                        options.account = Account.CREATOR.createFromParcel(parcel);
                        break;
                    case 4:
                        options.idTokenRequested = parcel.readInt() != 0;
                        break;
                    case 5:
                        options.serverAuthCodeRequested = parcel.readInt() != 0;
                        break;
                    case 6:
                        options.forceCodeForRefreshToken = parcel.readInt() != 0;
                        break;
                    case 7:
                        options.serverClientId = parcel.readString();
                        break;
                    default:
                        break;
                }
            }
            if (parcel.dataPosition() <= fEnd) {
                parcel.setDataPosition(fEnd);
            } else {
                throw new IllegalArgumentException("Invalid sign-in option field");
            }
        }
        return options;
    }
}
