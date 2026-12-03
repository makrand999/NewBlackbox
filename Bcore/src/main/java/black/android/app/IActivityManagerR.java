package black.android.app;

import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;

import top.niunaijun.blackreflection.annotation.BClassName;
import top.niunaijun.blackreflection.annotation.BMethod;
import top.niunaijun.blackreflection.annotation.BParamClassName;

@BClassName("android.app.IActivityManager")
public interface IActivityManagerR {
    @BMethod
    Integer startActivity(@BParamClassName("android.app.IApplicationThread") Object caller, String callingPackage,
                          String callingFeatureId, Intent intent, String resolvedType, IBinder resultTo,
                          String resultWho, int requestCode, int startFlags,
                          @BParamClassName("android.app.ProfilerInfo") Object profilerInfo, Bundle bOptions);
}
