package dev.wander.android.opentagviewer.source.samsung;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Samsung's side of the protocol, in memory: canned answers by address, a record of what was
 * asked, and the encryption done from the other end.
 */
final class FakeSamsung implements SamsungHttp {
    static final String AUTH = "https://eu-auth2.samsungosp.com";
    static final long NOW = 1_800_000_000_000L;

    static final SamsungAccount.Codec BASE64 = new SamsungAccount.Codec() {
        @Override
        public String encode(final byte[] data) {
            return Base64.getEncoder().encodeToString(data);
        }

        @Override
        public String encodeUrlSafe(final byte[] data) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
        }

        @Override
        public byte[] decode(final String text) {
            return Base64.getDecoder().decode(text);
        }
    };

    static final class Request {
        final String method;
        final String url;
        final Map<String, String> headers;
        final String body;

        Request(final String method, final String url, final Map<String, String> headers, final String body) {
            this.method = method;
            this.url = url;
            this.headers = headers;
            this.body = body;
        }

        String address() {
            return this.url.split("\\?")[0];
        }

        Map<String, String> query() {
            return fields(this.url.substring(this.url.indexOf('?') + 1));
        }

        Map<String, String> form() {
            return fields(this.body);
        }

        /** What an execute call asked the Find app to do. */
        JSONObject parameters() throws JSONException {
            return new JSONObject(this.body).getJSONObject("parameters");
        }
    }

    interface Answer {
        Response to(Request request) throws Exception;
    }

    final KeyPair keys;
    final List<Request> requests = new ArrayList<>();
    private final Map<String, Answer> answers = new HashMap<>();

    FakeSamsung() {
        try {
            final KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            this.keys = generator.generateKeyPair();
            this.answer(SamsungAccount.ENTRY_POINT_URL, 200, new JSONObject()
                    .put("chkDoNum", 3)
                    .put("pkiPublicKey", BASE64.encode(this.keys.getPublic().getEncoded()))
                    .put("signInURI", "https://account.samsung.com/accounts/ANDROIDSDK/signInGate").toString());
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
        this.answer(AUTH + "/auth/oauth2/v2/authorize", 200, "{\"code\":\"st-code\"}");
        this.answer(AUTH + "/auth/oauth2/token", 200,
                "{\"access_token\":\"st-token\",\"access_token_expires_in\":\"86400\"}");
    }

    FakeSamsung answer(final String address, final int code, final String body) {
        return this.answer(address, request -> new Response(code, body));
    }

    FakeSamsung answer(final String address, final Answer answer) {
        this.answers.put(address, answer);
        return this;
    }

    @Override
    public Response send(final String method, final String url, final Map<String, String> headers, final String body)
            throws IOException {
        final Request request = new Request(method, url, headers, body);
        this.requests.add(request);
        final Answer answer = this.answers.get(request.address());
        try {
            return answer == null ? new Response(404, "{}") : answer.to(request);
        } catch (final IOException e) {
            throw e;
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    List<Request> to(final String address) {
        return this.requests.stream().filter(r -> r.address().equals(address)).collect(Collectors.toList());
    }

    Request last() {
        return this.requests.get(this.requests.size() - 1);
    }

    static Map<String, String> fields(final String encoded) {
        final Map<String, String> fields = new HashMap<>();
        for (final String part : encoded.split("&")) {
            final int equals = part.indexOf('=');
            try {
                fields.put(part.substring(0, equals), URLDecoder.decode(part.substring(equals + 1), "UTF-8"));
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        }
        return fields;
    }

    /** Opens the sign-in address as Samsung's page does, with the private key. */
    JSONObject openSvcParam(final String signInUrl) throws Exception {
        final JSONObject envelope = new JSONObject(new String(
                BASE64.decode(fields(signInUrl.substring(signInUrl.indexOf('?') + 1)).get("svcParam")),
                StandardCharsets.UTF_8));
        final Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.DECRYPT_MODE, this.keys.getPrivate());
        final byte[] key = BASE64.decode(new String(
                rsa.doFinal(BASE64.decode(envelope.getString("svcEncKY"))), StandardCharsets.UTF_8));
        final Cipher aes = Cipher.getInstance("AES/CBC/PKCS5Padding");
        aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new IvParameterSpec(unhex(envelope.getString("svcEncIV"))));
        return new JSONObject(new String(
                aes.doFinal(BASE64.decode(envelope.getString("svcEncParam"))), StandardCharsets.UTF_8));
    }

    /** The address Samsung sends the browser to at the end of a sign-in. */
    static String callback(final String state, final String authServer) throws Exception {
        final String key = "answer-key-0123456789";
        return SamsungAccount.REDIRECT_URI + "?state=" + ecb(key, state)
                + "&auth_server_url=" + ecb(authServer, key)
                + "&code=" + ecb("code-1", key)
                + "&retValue=" + ecb("me@example.com", key);
    }

    private static String ecb(final String value, final String key) throws Exception {
        final Cipher aes = Cipher.getInstance("AES/ECB/PKCS5Padding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(
                Arrays.copyOf(key.getBytes(StandardCharsets.UTF_8), 16), "AES"));
        final StringBuilder hex = new StringBuilder();
        for (final byte b : aes.doFinal(value.getBytes(StandardCharsets.UTF_8))) hex.append(String.format("%02X", b));
        return hex.toString();
    }

    private static byte[] unhex(final String hex) {
        final byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        return out;
    }
}
