package dev.wander.android.opentagviewer.source.samsung;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.junit.function.ThrowingRunnable;

/** The Samsung sign-in, with {@link FakeSamsung} undoing the encryption from the other end. */
public class SamsungAccountTest {
    private static final String AUTHENTICATE = FakeSamsung.AUTH + "/auth/oauth2/authenticate";
    private static final String AUTHORIZE = FakeSamsung.AUTH + "/auth/oauth2/v2/authorize";

    private final FakeSamsung samsung = new FakeSamsung();
    private final AtomicLong clock = new AtomicLong(FakeSamsung.NOW);
    private final SamsungAccount account = new SamsungAccount(this.samsung, FakeSamsung.BASE64, this.clock::get);

    static SamsungAccount.Grant grant() {
        return new SamsungAccount.Grant(FakeSamsung.AUTH, "master", "me", "me@example.com", "device-1");
    }

    private static SamsungException.Kind kindOf(final ThrowingRunnable call) {
        return assertThrows(SamsungException.class, call).kind();
    }

    @Test
    public void samsungCanReadTheSignInLink() throws Exception {
        final SamsungAccount.SignIn signIn = this.account.startSignIn(Locale.forLanguageTag("tr-TR"), null);

        assertTrue(signIn.url.startsWith("https://account.samsung.com/accounts/ANDROIDSDK/signInGate?locale=tr-TR&"));
        assertTrue(signIn.url.endsWith("&mode=C"));
        final JSONObject asked = this.samsung.openSvcParam(signIn.url);
        assertEquals("yfrtglt53o", asked.getString("clientId"));
        assertEquals(SamsungAccount.REDIRECT_URI, asked.getString("redirect_uri"));
        assertEquals("tr", asked.getString("countryCode"));
        assertEquals(signIn.pending.state, asked.getString("state"));
        assertEquals(20, signIn.pending.state.length());
        assertEquals(43, signIn.pending.codeVerifier.length());
        assertEquals("ANID:" + signIn.pending.deviceId, asked.getString("devicePhysicalAddressText"));
        assertEquals(FakeSamsung.BASE64.encodeUrlSafe(MessageDigest.getInstance("SHA-256")
                        .digest(signIn.pending.codeVerifier.getBytes(StandardCharsets.UTF_8))),
                asked.getString("code_challenge"));
    }

    @Test
    public void aLaterSignInIsTheSameDevice() throws Exception {
        assertEquals("known", this.account.startSignIn(Locale.US, "known").pending.deviceId);
    }

    @Test
    public void theAnswerBecomesAGrant() throws Exception {
        final SamsungAccount.Pending pending = this.account.startSignIn(Locale.US, null).pending;
        this.samsung.answer(AUTHENTICATE, 200, "{\"userauth_token\":\"master\",\"userId\":\"me\"}");

        // European accounts are named by a bare host
        final SamsungAccount.Grant grant = this.account.completeSignIn(
                SamsungAccount.Pending.fromJson(pending.toJson()),
                FakeSamsung.callback(pending.state, "eu-auth2.samsungosp.com"));

        final Map<String, String> form = this.samsung.last().form();
        assertEquals("code-1", form.get("code"));
        assertEquals(pending.codeVerifier, form.get("code_verifier"));
        assertEquals("me@example.com", form.get("username"));
        assertEquals("me@example.com", grant.loginId());
        final SamsungAccount.Grant stored = SamsungAccount.Grant.fromJson(grant.toJson());
        assertEquals("master", stored.userAuthToken);
        assertEquals("me", stored.userId);
        assertEquals(FakeSamsung.AUTH, stored.authServer);
        assertEquals(pending.deviceId, stored.deviceId);
    }

    @Test
    public void anAnswerToAnotherSignInIsRefusedWithoutAskingSamsung() throws Exception {
        final SamsungAccount.Pending pending = this.account.startSignIn(Locale.US, null).pending;
        final int before = this.samsung.requests.size();

        for (final String answer : new String[]{
                FakeSamsung.callback("another-state-000000", FakeSamsung.AUTH),
                SamsungAccount.REDIRECT_URI, SamsungAccount.REDIRECT_URI + "?state=zz&code=1",
                "https://example.com/?code=1"}) {
            assertEquals(answer, SamsungException.Kind.NOT_THIS_SIGN_IN,
                    kindOf(() -> this.account.completeSignIn(pending, answer)));
        }
        assertEquals(before, this.samsung.requests.size());
    }

    @Test
    public void aLinkLeftLyingIsNoLongerGood() throws Exception {
        final SamsungAccount.Pending pending = this.account.startSignIn(Locale.US, null).pending;
        final String answer = FakeSamsung.callback(pending.state, FakeSamsung.AUTH);
        this.clock.addAndGet(SamsungAccount.PENDING_MAX_AGE_MS + 1);

        assertEquals(SamsungException.Kind.NOT_THIS_SIGN_IN,
                kindOf(() -> this.account.completeSignIn(pending, answer)));
    }

    @Test
    public void theGrantIsOnlyEverSentToSamsung() throws Exception {
        assertEquals("https://account.samsung.com", SamsungAccount.trustedAuthServer("https://account.samsung.com/"));
        assertEquals("https://us-auth2.samsungosp.com", SamsungAccount.trustedAuthServer("us-auth2.samsungosp.com"));
        for (final String other : new String[]{"", "http://account.samsung.com", "samsungosp.com.evil.example",
                "evilsamsungosp.com", "https://me@account.samsung.com", "https://account.samsung.com:8443",
                "https://account.samsung.com/path", "https://account.samsung.com?x=1", "not a host"}) {
            assertEquals(other, SamsungException.Kind.UNEXPECTED,
                    kindOf(() -> SamsungAccount.trustedAuthServer(other)));
        }
    }

    @Test
    public void onlyTheWholeAddressIsTheCallback() {
        assertTrue(SamsungAccount.isCallback(SamsungAccount.REDIRECT_URI + "?code=1"));
        assertTrue(SamsungAccount.isCallback(SamsungAccount.REDIRECT_URI + "/?code=1"));
        assertFalse(SamsungAccount.isCallback(SamsungAccount.REDIRECT_URI + "0?code=1"));
        assertFalse(SamsungAccount.isCallback(null));
    }

    @Test
    public void theGrantMintsAToken() throws Exception {
        final SamsungAccount.Token token = this.account.mintToken(grant());

        assertEquals("st-token", token.accessToken);
        assertEquals(FakeSamsung.NOW + 86_400_000L, token.expiresAtMs);
        final Map<String, String> asked = this.samsung.to(AUTHORIZE).get(0).query();
        assertEquals("master", asked.get("userauth_token"));
        assertEquals("6iado3s6jc", asked.get("client_id"));
        assertEquals("me@example.com", asked.get("login_id"));
        final Map<String, String> exchanged = this.samsung.last().form();
        assertEquals("st-code", exchanged.get("code"));
        assertEquals(asked.get("code_challenge"), FakeSamsung.BASE64.encodeUrlSafe(MessageDigest.getInstance("SHA-256")
                .digest(exchanged.get("code_verifier").getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    public void anAccountThatHasNotAcceptedThePolicyIsAskedWithoutItsName() throws Exception {
        this.samsung.answer(AUTHORIZE, request -> request.query().containsKey("login_id")
                ? new SamsungHttp.Response(200, "{\"code\":null,\"privacyAccepted\":\"N\"}")
                : new SamsungHttp.Response(200, "{\"code\":\"second\"}"));

        this.account.mintToken(grant());

        assertEquals(2, this.samsung.to(AUTHORIZE).size());
        assertEquals("second", this.samsung.last().form().get("code"));
    }

    @Test
    public void aRefusalAndABusyServerAreToldApart() {
        this.samsung.answer(AUTHORIZE, 401, "");
        assertEquals(SamsungException.Kind.SIGN_IN_REFUSED, kindOf(() -> this.account.mintToken(grant())));
        this.samsung.answer(AUTHORIZE, 503, "");
        assertEquals(SamsungException.Kind.CONNECTION, kindOf(() -> this.account.mintToken(grant())));
        this.samsung.answer(AUTHORIZE, 200, "<html>");
        assertEquals(SamsungException.Kind.UNEXPECTED, kindOf(() -> this.account.mintToken(grant())));
    }

    @Test
    public void anErrorNeverRepeatsTheAddressWithItsToken() {
        this.samsung.answer(AUTHORIZE, request -> {
            throw new SocketTimeoutException("timeout at " + request.url);
        });
        final SamsungException error = assertThrows(SamsungException.class, () -> this.account.mintToken(grant()));
        assertEquals("SmartThings authorization: SocketTimeoutException", error.getMessage());
        assertNull(error.getCause());
    }

    @Test
    public void theKeyDerivationIsPbkdf2() throws Exception {
        final byte[] salt = "0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        for (final int iterations : new int[]{1, 2, 1000}) {
            final byte[] expected = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(new PBEKeySpec("password".toCharArray(), salt, iterations, 128)).getEncoded();
            assertArrayEquals(Arrays.copyOf(expected, 16), SamsungAccount.pbkdf2Sha256(
                    "password".getBytes(StandardCharsets.UTF_8), salt, iterations));
        }
    }
}
