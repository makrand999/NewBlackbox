package top.niunaijun.blackbox.gms;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

import top.niunaijun.blackbox.gms.embedded.MicroGAuthProtocol;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class GmsAuthProtocolAndPlanTest {

    @Test
    public void statusCodeMapsCommonExceptions() {
        assertEquals(10, GoogleAuthRequestPlan.statusCode(
                new RuntimeException(new IllegalStateException("UnregisteredOnApiConsole"))));
        assertEquals(10, GoogleAuthRequestPlan.statusCode(
                new RuntimeException("UNREGISTERED_ON_API_CONSOLE")));
        assertEquals(14, GoogleAuthRequestPlan.statusCode(new TimeoutException("timed out")));
        assertEquals(16, GoogleAuthRequestPlan.statusCode(new CancellationException("cancelled")));
        assertEquals(16, GoogleAuthRequestPlan.statusCode(new InterruptedException("interrupted")));
        assertEquals(7, GoogleAuthRequestPlan.statusCode(new IOException("network error")));
        assertEquals(10, GoogleAuthRequestPlan.statusCode(new IllegalArgumentException("bad arg")));
        assertEquals(10, GoogleAuthRequestPlan.statusCode(new SecurityException("denied")));
        assertEquals(8, GoogleAuthRequestPlan.statusCode(new IllegalStateException("unknown")));
    }

    @Test
    public void tokenTypesBuildsExpectedServices() {
        List<String> both = GoogleAuthRequestPlan.tokenTypes(
                "client-123.apps.googleusercontent.com",
                Arrays.asList("openid", "email", "openid", " profile "),
                true,
                true);
        assertEquals(Arrays.asList(
                "audience:server:client_id:client-123.apps.googleusercontent.com",
                "oauth2:server:client_id:client-123.apps.googleusercontent.com:api_scope:openid email profile"),
                both);

        List<String> oauthOnly = GoogleAuthRequestPlan.tokenTypes(
                null, Collections.emptyList(), false, false);
        assertEquals(Collections.singletonList("oauth2:openid email profile"), oauthOnly);
    }

    @Test
    public void tokenTypesRejectsMissingClientIdWhenRequired() {
        try {
            GoogleAuthRequestPlan.tokenTypes("   ", Collections.singletonList("email"), true, false);
            fail("Expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("client ID"));
        }
    }

    @Test
    public void protobufRoundTripDecodesVarintFixed64AndStrings() throws Exception {
        byte[] encoded = new MicroGAuthProtocol.Proto()
                .string(1, "user@example.com")
                .number(2, 42L)
                .fixed64(3, 0x0102030405060708L)
                .encode();

        List<MicroGAuthProtocol.Field> fields = MicroGAuthProtocol.decode(encoded);
        assertEquals(3, fields.size());
        assertEquals(1, fields.get(0).id);
        assertEquals("user@example.com", fields.get(0).text());
        assertEquals(2, fields.get(1).id);
        assertEquals(42L, fields.get(1).number);
        assertEquals(3, fields.get(2).id);
        assertEquals(0x0102030405060708L, fields.get(2).number);
    }

    @Test
    public void formAndResponseCodecMatchesGoogleAuthFormat() throws Exception {
        Map<String, String> fields = MicroGAuthProtocol.authFields(
                "1234567890",
                "alice@gmail.com",
                "aas_et/test-token",
                "audience:server:client_id:abc",
                "com.example.game",
                "deadbeef");
        byte[] body = MicroGAuthProtocol.form(fields);
        String bodyStr = new String(body, StandardCharsets.UTF_8);
        assertTrue(bodyStr.contains("Email=alice%40gmail.com"));
        assertTrue(bodyStr.contains("app=com.example.game"));
        assertTrue(bodyStr.contains("callerPkg=com.google.android.gms"));

        Map<String, String> parsed = MicroGAuthProtocol.response(
                "Auth=ya29.token\nExpiresInDurationSec=3600\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("ya29.token", parsed.get("Auth"));
        assertEquals("3600", parsed.get("ExpiresInDurationSec"));
    }

    @Test
    public void brokerRecognizesAuthServiceIds() {
        assertEquals("com.google.android.gms.common.internal.IGmsServiceBroker",
                GmsServiceBrokerProxy.DESCRIPTOR);
        assertEquals(46, GmsServiceBrokerProxy.TRANSACTION_GET_SERVICE);
        assertTrue(GmsServiceBrokerProxy.isAuthService(1));
        assertTrue(GmsServiceBrokerProxy.isAuthService(44));
        assertTrue(GmsServiceBrokerProxy.isAuthService(91));
        assertTrue(GmsServiceBrokerProxy.isAuthService(224));
        assertFalse(GmsServiceBrokerProxy.isAuthService(999));
    }
}
