package dev.wander.android.opentagviewer.source.samsung;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * The one way this package reaches the network, behind an interface so that the protocol on top
 * of it is tested on the JVM without Samsung.
 */
interface SamsungHttp {

    /** A response of any status: the callers tell a refusal from a server error themselves. */
    final class Response {
        final int code;
        final String body;

        Response(final int code, final String body) {
            this.code = code;
            this.body = body;
        }
    }

    /** @param body sent as is, with {@code headers} naming its type; null for none. */
    Response send(String method, String url, Map<String, String> headers, String body) throws IOException;

    static String encode(final String text) {
        try {
            // Percent-encoding, not form encoding, so a space is right in a path or a query
            return URLEncoder.encode(text, "UTF-8").replace("+", "%20");
        } catch (final UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code a=1&b=2}, for a query string or a form body. */
    static String form(final Map<String, String> fields) {
        final StringBuilder sb = new StringBuilder();
        for (final Map.Entry<String, String> field : fields.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(encode(field.getKey())).append('=').append(encode(field.getValue()));
        }
        return sb.toString();
    }

    /**
     * Redirects are never followed: tokens travel in these query strings and bodies, and nothing
     * here is meant to be redirected.
     */
    SamsungHttp REAL = (method, url, headers, body) -> {
        final HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod(method);
            c.setConnectTimeout(15_000);
            c.setReadTimeout(20_000);
            for (final Map.Entry<String, String> header : headers.entrySet()) {
                c.setRequestProperty(header.getKey(), header.getValue());
            }
            if (body != null) {
                c.setDoOutput(true);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            final int code = c.getResponseCode();
            final InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            if (in == null) return new Response(code, "");
            try (InputStream stream = in) {
                final ByteArrayOutputStream buf = new ByteArrayOutputStream();
                final byte[] chunk = new byte[8192];
                int n;
                while ((n = stream.read(chunk)) > 0) buf.write(chunk, 0, n);
                return new Response(code, buf.toString("UTF-8"));
            }
        } finally {
            c.disconnect();
        }
    };
}
