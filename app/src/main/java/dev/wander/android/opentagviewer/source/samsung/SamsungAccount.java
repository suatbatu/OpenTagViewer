package dev.wander.android.opentagviewer.source.samsung;

import android.util.Base64;

import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Samsung Account sign-in, and the SmartThings token it can mint.
 *
 * <p>Samsung has no public API for this. The person signs in on Samsung's own page, in their own
 * browser, so the password never passes through this app. Samsung hands the result to an
 * {@code ms-app://} address meant for its Windows app, which {@code SamsungAccountActivity}
 * receives. Exchanging it gives a long-lived grant, and the grant mints a SmartThings token
 * whenever one is needed.
 *
 * <p>Ported from ha-smartthings-find's {@code account.py} (MIT) and checked against uTag's
 * protocol notes - see NOTICE. Every constant and every step of the encryption is Samsung's
 * protocol, not a choice made here.
 */
public final class SamsungAccount {
    static final String ENTRY_POINT_URL = "https://account.samsung.com/accounts/ANDROIDSDK/getEntryPoint";
    /** The manifest's intent filter on SamsungAccountActivity has to name the same address. */
    static final String REDIRECT_URI = "ms-app://s-1-15-2-4027708247-2189610-1983755848-2937435718-"
            + "1578786913-2158692839-1974417358";
    static final String AUTH_CLIENT_ID = "yfrtglt53o";
    static final String SMARTTHINGS_CLIENT_ID = "6iado3s6jc";
    static final String SMARTTHINGS_SCOPE = "iot.client";

    /** A sign-in link has to be completed within this time. */
    static final long PENDING_MAX_AGE_MS = 15 * 60_000L;
    private static final long DEFAULT_TOKEN_LIFETIME_S = 3600;
    /** {@code chkDoNum} is an iteration count sent by a server; it has only ever been 1. */
    private static final int MAX_ITERATIONS = 100_000;

    /** {@code android.util.Base64} is a stub on the JVM, {@code java.util.Base64} needs API 26. */
    interface Codec {
        String encode(byte[] data);

        String encodeUrlSafe(byte[] data);

        byte[] decode(String text);

        Codec ANDROID = new Codec() {
            @Override
            public String encode(final byte[] data) {
                return Base64.encodeToString(data, Base64.NO_WRAP);
            }

            @Override
            public String encodeUrlSafe(final byte[] data) {
                return Base64.encodeToString(data, Base64.NO_WRAP | Base64.NO_PADDING | Base64.URL_SAFE);
            }

            @Override
            public byte[] decode(final String text) {
                return Base64.decode(text, Base64.DEFAULT);
            }
        };
    }

    /** The secrets of a sign-in link, kept until its callback arrives. */
    public static final class Pending {
        final String state;
        final String codeVerifier;
        final String deviceId;
        final long createdAtMs;

        Pending(final String state, final String codeVerifier, final String deviceId, final long createdAtMs) {
            this.state = state;
            this.codeVerifier = codeVerifier;
            this.deviceId = deviceId;
            this.createdAtMs = createdAtMs;
        }

        public String toJson() {
            return json("state", this.state, "code_verifier", this.codeVerifier,
                    "device_id", this.deviceId, "created_at", Long.toString(this.createdAtMs)).toString();
        }

        @Nullable
        public static Pending fromJson(@Nullable final String text) {
            try {
                final JSONObject o = new JSONObject(text == null ? "" : text);
                return new Pending(o.getString("state"), o.getString("code_verifier"),
                        o.getString("device_id"), Long.parseLong(o.getString("created_at")));
            } catch (final JSONException | NumberFormatException e) {
                return null;
            }
        }
    }

    /** The long-lived authorization of one Samsung account. As good as its password: encrypt it. */
    public static final class Grant {
        final String authServer;
        final String userAuthToken;
        final String userId;
        final String loginId;
        final String deviceId;

        Grant(final String authServer, final String userAuthToken, final String userId,
              final String loginId, final String deviceId) {
            this.authServer = authServer;
            this.userAuthToken = userAuthToken;
            this.userId = userId;
            this.loginId = loginId;
            this.deviceId = deviceId;
        }

        /** The e-mail address or phone number the account signs in with. */
        public String loginId() {
            return this.loginId;
        }

        public String toJson() {
            return json("auth_server_url", this.authServer, "userauth_token", this.userAuthToken,
                    "user_id", this.userId, "login_id", this.loginId, "device_id", this.deviceId).toString();
        }

        @Nullable
        public static Grant fromJson(@Nullable final String text) {
            try {
                final JSONObject o = new JSONObject(text == null ? "" : text);
                final Grant grant = new Grant(o.getString("auth_server_url"), o.getString("userauth_token"),
                        o.getString("user_id"), o.getString("login_id"), o.getString("device_id"));
                return grant.userAuthToken.isEmpty() || grant.userId.isEmpty() ? null : grant;
            } catch (final JSONException e) {
                return null;
            }
        }
    }

    public static final class SignIn {
        /** Samsung's sign-in page, to be opened in the browser. */
        public final String url;
        public final Pending pending;

        SignIn(final String url, final Pending pending) {
            this.url = url;
            this.pending = pending;
        }
    }

    /** A SmartThings access token. Kept in memory only. */
    static final class Token {
        final String accessToken;
        final long expiresAtMs;

        Token(final String accessToken, final long expiresAtMs) {
            this.accessToken = accessToken;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final SamsungHttp http;
    private final Codec base64;
    private final LongSupplier clock;
    private final SecureRandom random = new SecureRandom();

    public SamsungAccount() {
        this(SamsungHttp.REAL, Codec.ANDROID, System::currentTimeMillis);
    }

    /** For the JVM tests. */
    SamsungAccount(final SamsungHttp http, final Codec base64, final LongSupplier clock) {
        this.http = http;
        this.base64 = base64;
        this.clock = clock;
    }

    // ---- signing in ----

    /**
     * Makes a sign-in link. Blocking.
     *
     * @param knownDeviceId the device id of an earlier sign-in, so that Samsung goes on seeing one
     *                      installation rather than a new device each time; null for a new one
     */
    public SignIn startSignIn(final Locale locale, @Nullable final String knownDeviceId) throws IOException {
        final String step = "getEntryPoint";
        final JSONObject entry = body(step, this.send(step, "GET", ENTRY_POINT_URL, Collections.emptyMap(), null));
        try {
            final int chkDoNum = Integer.parseInt(entry.get("chkDoNum").toString());
            final PublicKey samsungKey = KeyFactory.getInstance("RSA").generatePublic(
                    new X509EncodedKeySpec(this.base64.decode(entry.getString("pkiPublicKey"))));
            final String signInUri = entry.getString("signInURI");
            if (chkDoNum < 1 || chkDoNum > MAX_ITERATIONS || !signInUri.startsWith("https://")) {
                throw new SamsungException(SamsungException.Kind.UNEXPECTED, step + ": unexpected response");
            }

            final Pending pending = new Pending(
                    this.randomText(15),
                    this.randomText(32),
                    knownDeviceId == null || knownDeviceId.isEmpty() ? toHex(this.randomBytes(16)) : knownDeviceId,
                    this.clock.getAsLong());
            final String svcParam = this.encryptSvcParam(
                    signInParameters(pending, this.codeChallenge(pending.codeVerifier), locale), chkDoNum, samsungKey);
            return new SignIn(signInUri + "?locale=" + SamsungHttp.encode(locale.toLanguageTag())
                    + "&svcParam=" + SamsungHttp.encode(svcParam) + "&mode=C", pending);
        } catch (final JSONException | NumberFormatException | GeneralSecurityException e) {
            throw new SamsungException(SamsungException.Kind.UNEXPECTED, step + ": unexpected response", e);
        }
    }

    private static JSONObject signInParameters(final Pending pending, final String challenge, final Locale locale) {
        final String country = locale.getCountry().isEmpty() ? "us" : locale.getCountry().toLowerCase(Locale.ROOT);
        return json(
                "clientId", AUTH_CLIENT_ID,
                "code_challenge", challenge,
                "code_challenge_method", "S256",
                "competitorDeviceYNFlag", "Y",
                "countryCode", country,
                "deviceInfo", "Google|com.android.chrome",
                "deviceModelID", "Pixel 8 Pro",
                "deviceName", "Google Pixel 8 Pro",
                "deviceOSVersion", "35",
                "devicePhysicalAddressText", "ANID:" + pending.deviceId,
                "deviceType", "APP",
                "deviceUniqueID", pending.deviceId,
                "redirect_uri", REDIRECT_URI,
                "replaceableClientConnectYN", "N",
                "replaceableClientId", "",
                "replaceableDevicePhysicalAddressText", "",
                "responseEncryptionType", "1",
                "responseEncryptionYNFlag", "Y",
                "scope", "",
                "state", pending.state,
                "svcIptLgnID", "",
                "iosYNFlag", "Y");
    }

    /** Exchanges the address Samsung redirected to for a grant. Blocking. */
    public Grant completeSignIn(final Pending pending, final String callback) throws IOException {
        final long age = this.clock.getAsLong() - pending.createdAtMs;
        if (age < -60_000 || age > PENDING_MAX_AGE_MS) {
            throw new SamsungException(SamsungException.Kind.NOT_THIS_SIGN_IN, "The sign-in link has expired");
        }
        final Map<String, String> answer = callbackFields(callback);
        final String authServer;
        final String code;
        final String loginId;
        try {
            final String responseKey = decryptCallbackValue(answer.get("state"), pending.state);
            authServer = decryptCallbackValue(answer.get("auth_server_url"), responseKey);
            code = decryptCallbackValue(answer.get("code"), responseKey);
            loginId = decryptCallbackValue(answer.get("retValue"), responseKey);
        } catch (final GeneralSecurityException | IllegalArgumentException e) {
            throw new SamsungException(SamsungException.Kind.NOT_THIS_SIGN_IN,
                    "The answer does not belong to this sign-in", e);
        }
        final String server = trustedAuthServer(authServer);

        final Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("serviceType", "M");
        form.put("client_id", AUTH_CLIENT_ID);
        form.put("code", code);
        form.put("code_verifier", pending.codeVerifier);
        form.put("username", loginId);
        form.put("physical_address_text", pending.deviceId);
        final String step = "Samsung sign-in";
        final JSONObject data = this.post(step, server + "/auth/oauth2/authenticate", form);

        final String token = text(data, "userauth_token", "userAuthToken");
        final String userId = text(data, "userId", "user_id");
        if (token.isEmpty() || userId.isEmpty()) {
            throw new SamsungException(SamsungException.Kind.UNEXPECTED, step + ": no account token in the response");
        }
        return new Grant(server, token, userId, loginId, pending.deviceId);
    }

    // ---- the SmartThings token ----

    /** Mints a SmartThings token from the grant. Blocking. */
    Token mintToken(final Grant grant) throws IOException {
        final String server = trustedAuthServer(grant.authServer);
        final String verifier = this.randomText(32);

        final Map<String, String> query = new LinkedHashMap<>();
        query.put("response_type", "code");
        query.put("client_id", SMARTTHINGS_CLIENT_ID);
        query.put("scope", SMARTTHINGS_SCOPE);
        query.put("code_challenge", this.codeChallenge(verifier));
        query.put("code_challenge_method", "S256");
        query.put("userauth_token", grant.userAuthToken);
        query.put("serviceType", "M");
        query.put("childAccountSupported", "Y");
        query.put("physical_address_text", grant.deviceId);
        query.put("login_id", grant.loginId);

        final String step = "SmartThings authorization";
        JSONObject data = this.authorize(step, server, query);
        if (text(data, "code").isEmpty() && "N".equals(text(data, "privacyAccepted"))) {
            query.remove("login_id");
            data = this.authorize(step, server, query);
        }
        final String code = text(data, "code");
        if (code.isEmpty()) {
            throw new SamsungException(SamsungException.Kind.SIGN_IN_REFUSED, step + ": Samsung did not issue a code");
        }

        final Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("client_id", SMARTTHINGS_CLIENT_ID);
        form.put("code", code);
        form.put("code_verifier", verifier);
        form.put("physical_address_text", grant.deviceId);
        final JSONObject token = this.post("SmartThings token", server + "/auth/oauth2/token", form);
        final String access = text(token, "access_token");
        if (access.isEmpty()) {
            throw new SamsungException(SamsungException.Kind.UNEXPECTED, "SmartThings token: none in the response");
        }
        final long lifetimeS = token.optLong("access_token_expires_in",
                token.optLong("expires_in", DEFAULT_TOKEN_LIFETIME_S));
        return new Token(access, this.clock.getAsLong() + lifetimeS * 1000L);
    }

    private JSONObject authorize(final String step, final String server, final Map<String, String> query)
            throws IOException {
        return body(step, this.send(step, "GET", server + "/auth/oauth2/v2/authorize?" + SamsungHttp.form(query),
                Collections.emptyMap(), null));
    }

    private JSONObject post(final String step, final String url, final Map<String, String> form) throws IOException {
        return body(step, this.send(step, "POST", url,
                Collections.singletonMap("Content-Type", "application/x-www-form-urlencoded"),
                SamsungHttp.form(form)));
    }

    private SamsungHttp.Response send(final String step, final String method, final String url,
                                      final Map<String, String> headers, final String body) throws IOException {
        try {
            return this.http.send(method, url, headers, body);
        } catch (final IOException e) {
            // Named by its class alone: the message can hold the address, and with it a token
            throw new SamsungException(SamsungException.Kind.CONNECTION,
                    step + ": " + e.getClass().getSimpleName());
        }
    }

    private static JSONObject body(final String step, final SamsungHttp.Response response) throws SamsungException {
        if (response.code == 429 || response.code >= 500) {
            throw new SamsungException(SamsungException.Kind.CONNECTION, step + ": HTTP " + response.code);
        }
        if (response.code == 400 || response.code == 401 || response.code == 403) {
            throw new SamsungException(SamsungException.Kind.SIGN_IN_REFUSED, step + ": HTTP " + response.code);
        }
        if (response.code != 200) {
            throw new SamsungException(SamsungException.Kind.UNEXPECTED, step + ": HTTP " + response.code);
        }
        try {
            return new JSONObject(response.body);
        } catch (final JSONException e) {
            // The cause is left out on purpose: org.json quotes the text it could not read
            throw new SamsungException(SamsungException.Kind.UNEXPECTED, step + ": not JSON");
        }
    }

    // ---- the protocol's own encryption ----

    /** The {@code svcParam} of the sign-in address: AES for the parameters, RSA for the AES key. */
    private String encryptSvcParam(final JSONObject parameters, final int chkDoNum, final PublicKey samsungKey)
            throws GeneralSecurityException {
        final String checkText = Integer.toString(chkDoNum);
        final String password = this.base64.encode(sha256(checkText.getBytes(StandardCharsets.UTF_8)));
        final byte[] key = pbkdf2Sha256(password.getBytes(StandardCharsets.UTF_8), this.randomBytes(16), chkDoNum);
        final byte[] iv = this.randomBytes(16);

        final Cipher aes = Cipher.getInstance("AES/CBC/PKCS5Padding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        final Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.ENCRYPT_MODE, samsungKey);

        final JSONObject envelope = json(
                "chkDoNum", checkText,
                "svcEncParam", this.base64.encode(aes.doFinal(plain(parameters).getBytes(StandardCharsets.UTF_8))),
                "svcEncKY", this.base64.encode(rsa.doFinal(
                        this.base64.encode(key).getBytes(StandardCharsets.UTF_8))),
                "svcEncIV", toHex(iv));
        return this.base64.encode(plain(envelope).getBytes(StandardCharsets.UTF_8));
    }

    /** The first 16 bytes. PBKDF2WithHmacSHA256 is not on Android before API 26; one block of it is this. */
    static byte[] pbkdf2Sha256(final byte[] password, final byte[] salt, final int iterations)
            throws GeneralSecurityException {
        final Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(password, "HmacSHA256"));
        mac.update(salt);
        byte[] u = mac.doFinal(new byte[]{0, 0, 0, 1});
        final byte[] out = u.clone();
        for (int i = 1; i < iterations; i++) {
            u = mac.doFinal(u);
            for (int j = 0; j < out.length; j++) out[j] ^= u[j];
        }
        return Arrays.copyOf(out, 16);
    }

    /** One field of the callback: hex of AES-ECB, as Samsung sends it. */
    static String decryptCallbackValue(@Nullable final String hex, final String key) throws GeneralSecurityException {
        if (hex == null || hex.isEmpty()) throw new IllegalArgumentException("A field is missing");
        final byte[] keyBytes = Arrays.copyOf(key.getBytes(StandardCharsets.UTF_8), 16);
        final Cipher aes = Cipher.getInstance("AES/ECB/PKCS5Padding");
        aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"));
        return new String(aes.doFinal(fromHex(hex)), StandardCharsets.UTF_8);
    }

    /** Whether this address is Samsung's sign-in callback at all, whichever sign-in it answers. */
    public static boolean isCallback(@Nullable final String address) {
        return address != null && address.toLowerCase(Locale.ROOT).startsWith(REDIRECT_URI)
                && (address.length() == REDIRECT_URI.length()
                || "/?#".indexOf(address.charAt(REDIRECT_URI.length())) >= 0);
    }

    private static Map<String, String> callbackFields(final String callback) throws SamsungException {
        if (!isCallback(callback)) {
            throw new SamsungException(SamsungException.Kind.NOT_THIS_SIGN_IN, "Not a Samsung sign-in answer");
        }
        final Map<String, String> fields = new HashMap<>();
        for (final String part : callback.substring(REDIRECT_URI.length()).split("[/?#&]")) {
            final int equals = part.indexOf('=');
            if (equals <= 0) continue;
            try {
                fields.put(part.substring(0, equals), URLDecoder.decode(part.substring(equals + 1), "UTF-8"));
            } catch (final Exception e) {
                throw new SamsungException(SamsungException.Kind.NOT_THIS_SIGN_IN, "Not a Samsung sign-in answer", e);
            }
        }
        return fields;
    }

    /**
     * The authentication server Samsung named, as an https address, refusing anything that is not
     * Samsung's: the grant is sent there. European accounts get a bare host
     * ({@code eu-auth2.samsungosp.com}).
     */
    static String trustedAuthServer(final String value) throws SamsungException {
        final String text = value.trim();
        final URI uri;
        try {
            uri = URI.create(text.contains("://") ? text : "https://" + text);
        } catch (final IllegalArgumentException e) {
            throw new SamsungException(SamsungException.Kind.UNEXPECTED, "Unusable Samsung server address");
        }
        final String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        final boolean samsungs = host.equals("account.samsung.com") || host.endsWith(".account.samsung.com")
                || host.equals("samsungosp.com") || host.endsWith(".samsungosp.com");
        final String path = uri.getPath() == null ? "" : uri.getPath();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !samsungs || uri.getUserInfo() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)
                || !(path.isEmpty() || path.equals("/")) || uri.getQuery() != null || uri.getFragment() != null) {
            throw new SamsungException(SamsungException.Kind.UNEXPECTED, "Not a Samsung server: " + host);
        }
        return "https://" + host;
    }

    private String codeChallenge(final String verifier) {
        try {
            return this.base64.encodeUrlSafe(sha256(verifier.getBytes(StandardCharsets.UTF_8)));
        } catch (final GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[] randomBytes(final int count) {
        final byte[] bytes = new byte[count];
        this.random.nextBytes(bytes);
        return bytes;
    }

    /** 15 bytes make the 20 characters of a state, 32 the 43 of a code verifier. */
    private String randomText(final int byteCount) {
        return this.base64.encodeUrlSafe(this.randomBytes(byteCount));
    }

    private static byte[] sha256(final byte[] data) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static String toHex(final byte[] bytes) {
        final StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (final byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b));
        return sb.toString();
    }

    private static byte[] fromHex(final String hex) {
        if (hex.length() % 2 != 0) throw new IllegalArgumentException("Odd number of hex digits");
        final byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    static JSONObject json(final String... keysAndValues) {
        final JSONObject o = new JSONObject();
        try {
            for (int i = 0; i < keysAndValues.length; i += 2) o.put(keysAndValues[i], keysAndValues[i + 1]);
        } catch (final JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    /** The first of these keys that holds something, or "". Android reads a JSON null as "null". */
    static String text(final JSONObject o, final String... keys) {
        for (final String key : keys) {
            final String value = o.isNull(key) ? "" : o.optString(key, "").trim();
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    /** Android writes {@code /} as {@code \/}. Valid, but not what Samsung's own apps send. */
    static String plain(final JSONObject o) {
        return o.toString().replace("\\/", "/");
    }
}
