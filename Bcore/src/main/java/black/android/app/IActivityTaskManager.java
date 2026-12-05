package black.android.app;

import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;

import top.niunaijun.blackreflection.annotation.BClassName;
import top.niunaijun.blackreflection.annotation.BMethod;
import top.niunaijun.blackreflection.annotation.BParamClassName;
import top.niunaijun.blackreflection.annotation.BStaticMethod;

@BClassName("android.app.IActivityTaskManager")
public interface IActivityTaskManager {
    @BClassName("android.app.IActivityTaskManager$Stub")
    interface Stub {
        @BStaticMethod
        IInterface asInterface(IBinder IBinder0);
    }

    @BClassName("android.app.IActivityTaskManager")
    interface Q {
        @BMethod
        Integer startActivity(@BParamClassName("android.app.IApplicationThread") Object caller, String callingPackage,
                              Intent intent, String resolvedType, IBinder resultTo, String resultWho, int requestCode,
                              int startFlags, @BParamClassName("android.app.ProfilerInfo") Object profilerInfo,
                              Bundle bOptions);
    }

    @BClassName("android.app.IActivityTaskManager")
    interface R {
        @BMethod
        Integer startActivity(@BParamClassName("android.app.IApplicationThread") Object caller, String callingPackage,
                              String callingFeatureId, Intent intent, String resolvedType, IBinder resultTo,
                              String resultWho, int requestCode, int startFlags,
                              @BParamClassName("android.app.ProfilerInfo") Object profilerInfo, Bundle bOptions);
    }
}
