package top.niunaijun.blackbox.fake.service;

public class IDomainVerificationManagerProxy extends SimpleSystemServiceProxy {
    public IDomainVerificationManagerProxy() {
        super("domain_verification", "android.content.pm.verify.domain.IDomainVerificationManager$Stub");
    }
}
