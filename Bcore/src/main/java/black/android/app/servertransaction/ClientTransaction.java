package black.android.app.servertransaction;

import android.os.IBinder;

import java.util.List;

import top.niunaijun.blackreflection.annotation.BClassName;
import top.niunaijun.blackreflection.annotation.BField;
import top.niunaijun.blackreflection.annotation.BMethod;

@BClassName("android.app.servertransaction.ClientTransaction")
public interface ClientTransaction {
    @BField
    List<Object> mActivityCallbacks();

    @BField
    List<Object> mTransactionItems();

    @BMethod
    List<Object> getTransactionItems();

    @BField
    IBinder mActivityToken();

    @BField
    Object mLifecycleStateRequest();
}
