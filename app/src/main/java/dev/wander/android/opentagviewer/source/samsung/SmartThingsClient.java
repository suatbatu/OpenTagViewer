package dev.wander.android.opentagviewer.source.samsung;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.function.LongSupplier;

import dev.wander.android.opentagviewer.data.model.BeaconLocationReport;
import dev.wander.android.opentagviewer.db.room.entity.LocationReport;

/**
 * SmartTags through the SmartThings API, as the Samsung Find screen of the SmartThings app reads
 * them: the account's device list for the tags themselves, and the "Find" app installed on the
 * account, which answers for their positions and passes on a ring request. Blocking: call from a
 * background thread.
 *
 * <p>Location ported from ha-smartthings-find's {@code smartthings.py}, ringing from
 * HA-SmartThings-Find's {@code utils.py} (both MIT), history from uTag's protocol notes - see
 * NOTICE. Not Samsung's website, which on some accounts no longer lists the tags.
 */
final class SmartThingsClient {
    private static final String APP_VERSION = "1.8.21.28";
    private static final String DEVICE_MODEL = "Google Pixel 8 Pro";
    private static final String USER_AGENT = "Android/OneApp/" + APP_VERSION + "/Main (" + DEVICE_MODEL
            + "; Android 14/14) SmartKit/4.423.1";
    private static final String DEVICES_URL = "https://client.smartthings.com/devices"
            + "?includeAllowedActions=true&includeMfuLocations=true&includeUserDevices=false"
            + "&excludeLocationDevices=false&includeGroups=true&includeHidden=true&exclusiveToHidden=false";
    private static final String INSTALLED_APPS_URL = "https://api.smartthings.com/installedapps";
    private static final String TAG_TYPE = "x.com.st.d.tag";
    private static final String FIND_PLUGIN = "com.samsung.android.plugin.fme";
    private static final int MAX_PAGES = 20;
    /** The most positions Samsung hands out at once. */
    private static final int HISTORY_LIMIT = 500;
    /** Renewed this long before it runs out, so that no request starts with a dying token. */
    private static final long TOKEN_MARGIN_MS = 10 * 60_000L;
    /**
     * After Samsung refuses the grant, it is left alone this long. The map refreshes every minute
     * and asks once per tag, and hammering a refusing sign-in is how an account gets locked.
     */
    static final long REFUSED_PAUSE_MS = 15 * 60_000L;

    private final SamsungHttp http;
    private final SamsungAccount account;
    private final SamsungAccount.Codec base64;
    private final LongSupplier clock;
    private final SamsungAccount.Grant grant;

    @Nullable
    private SamsungAccount.Token token;
    @Nullable
    private String findAppId;
    private long refusedAtMs;
    /** Volatile, so that a screen can ask without waiting behind a request that holds the lock. */
    @Nullable
    private volatile SamsungException refusal;

    SmartThingsClient(final SamsungHttp http, final SamsungAccount account, final SamsungAccount.Codec base64,
                      final LongSupplier clock, final SamsungAccount.Grant grant) {
        this.http = http;
        this.account = account;
        this.base64 = base64;
        this.clock = clock;
        this.grant = grant;
    }

    /** Whether Samsung refused the sign-in the last time it was used. */
    boolean isRefused() {
        return this.refusal != null;
    }

    // ---- what the app asks for ----

    /** The account's own tags and those shared with it; not everything else in the household. */
    List<SmartTag> tags() throws IOException {
        final List<SmartTag> tags = new ArrayList<>();
        for (final JSONObject item : this.pages("SmartTag list", DEVICES_URL)) {
            if (!TAG_TYPE.equals(item.optString("ocfDeviceType"))) continue;
            final String id = SamsungAccount.text(item, "deviceId");
            final JSONObject metadata = object(object(item, "bleD2D"), "metadata");
            if (id.isEmpty() || !this.isMine(metadata)) continue;
            final String name = SamsungAccount.text(item, "label", "name");
            tags.add(new SmartTag(id, name.isEmpty() ? "SmartTag" : name,
                    object(metadata, "e2eEncryption").optBoolean("enabled")));
        }
        return tags;
    }

    private boolean isMine(final JSONObject metadata) {
        if (this.grant.userId.equals(SamsungAccount.text(object(metadata, "onboardedBy"), "saGuid"))) return true;
        final JSONObject shareable = object(metadata, "shareable");
        if (!shareable.optBoolean("enabled")) return false;
        for (final JSONObject member : objects(shareable.optJSONArray("members"))) {
            if (this.grant.userId.equals(SamsungAccount.text(member, "saGuid"))) return true;
        }
        return false;
    }

    /** The last known position, or null when there is none that can be read. */
    @Nullable
    BeaconLocationReport lastPosition(final String tagId) throws IOException {
        final Map<String, String> which = new LinkedHashMap<>();
        which.put("stDids", tagId);
        final JSONObject answer = this.execute("SmartTag location", "GET", "/trackers/geolocation", null, which, null);
        BeaconLocationReport newest = null;
        for (final JSONObject item : objects(answer.optJSONArray("items"))) {
            if (!tagId.equals(SamsungAccount.text(item, "deviceId"))) continue;
            for (final BeaconLocationReport report : reports(item)) {
                if (newest == null || report.getTimestamp() > newest.getTimestamp()) newest = report;
            }
        }
        return newest;
    }

    /** Positions recorded between the two times, oldest first. Samsung keeps about seven days. */
    List<BeaconLocationReport> history(final String tagId, final long fromMs, final long toMs) throws IOException {
        final List<BeaconLocationReport> found = new ArrayList<>();
        long startMs = fromMs;
        for (int page = 0; page < MAX_PAGES; page++) {
            final JSONObject answer = this.execute("SmartTag history", "GET", "/trackerapi",
                    "/trackers/" + tagId + "/geolocations?order=asc&isSummary=false&startTime=" + startMs
                            + "&endTime=" + toMs + "&limit=" + HISTORY_LIMIT, null, null);
            final List<BeaconLocationReport> reports = reports(answer);
            found.addAll(reports);

            long newestMs = 0;
            for (final BeaconLocationReport report : reports) newestMs = Math.max(newestMs, report.getTimestamp());
            // A full page may have more behind it
            if (positions(answer).size() < HISTORY_LIMIT || newestMs < startMs) break;
            startMs = newestMs + 1;
        }
        return found;
    }

    /**
     * Asks for the tag to sound, or to stop. Accepted is all this says: the tag hears of it from
     * a Galaxy phone or tablet near it, and with none around nothing sounds.
     */
    void ring(final String tagId, final boolean start) throws IOException {
        this.execute(start ? "SmartTag ring" : "SmartTag ring stop", "PUT", "/trackerapi",
                "/trackers/" + tagId + "/ring", null,
                SamsungAccount.json("command", start ? "start" : "stop"));
    }

    // ---- reading positions ----

    private static List<JSONObject> positions(final JSONObject holder) {
        // The projects this is ported from disagree on the spelling, so both are read
        return objects(holder.optJSONArray("geolocations") != null
                ? holder.optJSONArray("geolocations") : holder.optJSONArray("geoLocations"));
    }

    static List<BeaconLocationReport> reports(final JSONObject holder) {
        final List<BeaconLocationReport> reports = new ArrayList<>();
        for (final JSONObject position : positions(holder)) {
            final double latitude = number(position, "latitude");
            final double longitude = number(position, "longitude");
            final long timeMs = position.optLong("lastUpdateTime");
            // An encrypted position is base64 where the number would be, and 0,0 is no place for a tag
            if (Double.isNaN(latitude) || Double.isNaN(longitude) || timeMs <= 0
                    || Math.abs(latitude) > 90 || Math.abs(longitude) > 180
                    || (latitude == 0 && longitude == 0)) {
                continue;
            }
            final double accuracy = number(position, "accuracy");
            reports.add(BeaconLocationReport.builder()
                    .publishedAt(timeMs)
                    .description("Samsung Find")
                    .timestamp(timeMs)
                    .confidence(0)
                    .latitude(latitude)
                    .longitude(longitude)
                    .horizontalAccuracy(Double.isNaN(accuracy) ? 0 : Math.round(accuracy))
                    .status(0)
                    .provenance(LocationReport.PROVENANCE_SAMSUNG)
                    .build());
        }
        return reports;
    }

    /** Samsung sends numbers as text; NaN for anything that is not a finite one. */
    private static double number(final JSONObject o, final String key) {
        try {
            final double value = Double.parseDouble(SamsungAccount.text(o, key));
            return Double.isInfinite(value) ? Double.NaN : value;
        } catch (final NumberFormatException e) {
            return Double.NaN;
        }
    }

    // ---- requests ----

    /** One call through the Find app installed on the account, returning the inner answer. */
    private JSONObject execute(final String step, final String method, final String uri, @Nullable final String extraUri,
                               @Nullable final Map<String, String> extra, @Nullable final JSONObject body)
            throws IOException {
        final Body request = accessToken -> {
            final JSONObject parameters = SamsungAccount.json(
                    "requester", this.grant.userId,
                    "requesterToken", accessToken,
                    "clientType", "aPlugin",
                    "clientVersion", "1",
                    "method", method,
                    "uri", uri,
                    "encodedHeaders", "",
                    "encodedBody", body == null ? "" : this.base64.encode(
                            SamsungAccount.plain(body).getBytes(StandardCharsets.UTF_8)));
            parameters.put("extraUri", extraUri == null ? JSONObject.NULL : extraUri);
            if (extra != null) {
                for (final Map.Entry<String, String> e : extra.entrySet()) parameters.put(e.getKey(), e.getValue());
            }
            return new JSONObject().put("client", this.describeClient()).put("parameters", parameters);
        };

        final String url = INSTALLED_APPS_URL + "/" + this.findAppId() + "/execute";
        JSONObject answer = this.call(step, "POST", url, request);
        if (answer.optInt("statusCode", 200) == 401) {
            // The token also travels inside the request, and can be refused there while the
            // request itself is answered with 200
            this.accessToken(true);
            answer = this.call(step, "POST", url, request);
        }

        final int status = answer.optInt("statusCode", 200);
        if (status != 200) {
            // The app may have been reinstalled under another id: look it up again next time
            this.forgetFindApp();
            throw new SamsungException(SamsungException.Kind.UNEXPECTED,
                    (step + ": status " + status + " " + SamsungAccount.text(answer, "errorCode")).trim());
        }
        // The answer itself, as an object or as the text of one
        final Object message = answer.opt("message");
        if (message instanceof JSONObject) return (JSONObject) message;
        try {
            return new JSONObject(message instanceof String ? (String) message : "{}");
        } catch (final JSONException e) {
            return new JSONObject();
        }
    }

    private JSONObject describeClient() throws JSONException {
        final JSONObject client = SamsungAccount.json(
                "displayMode", "LIGHT",
                "language", language(),
                "mobileDeviceId", this.grant.deviceId,
                "os", "Android",
                "samsungAccountId", this.grant.userId,
                "timeZoneOffset", timeZoneOffset(TimeZone.getDefault().getOffset(this.clock.getAsLong())),
                "version", APP_VERSION);
        return client.put("supportedTemplates", new JSONArray(Arrays.asList(
                "BASIC_V1", "BASIC_V2", "BASIC_V3", "BASIC_V4", "BASIC_V5", "BASIC_V6", "BASIC_V7")));
    }

    static String timeZoneOffset(final int offsetMs) {
        final int minutes = Math.abs(offsetMs) / 60_000;
        return String.format(Locale.ROOT, "UTC%s%02d:%02d", offsetMs < 0 ? "-" : "+", minutes / 60, minutes % 60);
    }

    private static String language() {
        final String tag = Locale.getDefault().toLanguageTag();
        return tag.isEmpty() || tag.equals("und") ? "en-US" : tag;
    }

    private String findAppId() throws IOException {
        synchronized (this) {
            if (this.findAppId != null) return this.findAppId;
        }
        for (final JSONObject app : this.pages("SmartThings apps", INSTALLED_APPS_URL + "?allowed=true")) {
            final String id = SamsungAccount.text(app, "installedAppId");
            if (FIND_PLUGIN.equals(SamsungAccount.text(object(app, "ui"), "pluginId")) && !id.isEmpty()) {
                synchronized (this) {
                    this.findAppId = id;
                }
                return id;
            }
        }
        throw new SamsungException(SamsungException.Kind.UNEXPECTED,
                "SmartThings Find is not set up on this Samsung account");
    }

    private synchronized void forgetFindApp() {
        this.findAppId = null;
    }

    /** Every item of a paged list. The next page is followed only on the same server. */
    private List<JSONObject> pages(final String step, final String firstUrl) throws IOException {
        final String host = URI.create(firstUrl).getHost();
        final List<JSONObject> items = new ArrayList<>();
        final Set<String> seen = new HashSet<>();
        String url = firstUrl;
        while (url != null && seen.size() < MAX_PAGES && seen.add(url)) {
            final JSONObject page = this.call(step, "GET", url, null);
            items.addAll(objects(page.optJSONArray("items")));
            final String next = SamsungAccount.text(object(object(page, "_links"), "next"), "href");
            url = next.startsWith("https://" + host + "/") ? next : null;
        }
        return items;
    }

    private interface Body {
        JSONObject with(String accessToken) throws JSONException;
    }

    /** One request; when the token is refused, once more with a new one. */
    private JSONObject call(final String step, final String method, final String url, @Nullable final Body body)
            throws IOException {
        int refusedWith = 0;
        for (int attempt = 0; attempt < 2; attempt++) {
            final String accessToken = this.accessToken(attempt > 0);
            final SamsungHttp.Response response;
            try {
                response = this.http.send(method, url, headers(accessToken, body != null),
                        body == null ? null : SamsungAccount.plain(body.with(accessToken)));
            } catch (final JSONException e) {
                throw new IllegalStateException(e);
            } catch (final IOException e) {
                throw new SamsungException(SamsungException.Kind.CONNECTION,
                        step + ": " + e.getClass().getSimpleName());
            }
            if (response.code == 401 || response.code == 403) {
                refusedWith = response.code;
                continue;
            }
            if (response.code == 429 || response.code >= 500) {
                throw new SamsungException(SamsungException.Kind.CONNECTION, step + ": HTTP " + response.code);
            }
            if (response.code != 200) {
                throw new SamsungException(SamsungException.Kind.UNEXPECTED, step + ": HTTP " + response.code);
            }
            try {
                return new JSONObject(response.body);
            } catch (final JSONException e) {
                throw new SamsungException(SamsungException.Kind.UNEXPECTED, step + ": not JSON");
            }
        }
        // Not SIGN_IN_REFUSED: the account had just issued a new token, so the sign-in is fine
        throw new SamsungException(SamsungException.Kind.UNEXPECTED, step + ": HTTP " + refusedWith);
    }

    private static Map<String, String> headers(final String accessToken, final boolean hasBody) {
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + accessToken);
        headers.put("Accept", "application/vnd.smartthings+json;v=1");
        headers.put("Accept-Language", language());
        headers.put("User-Agent", USER_AGENT);
        headers.put("X-St-Client-Appversion", APP_VERSION);
        headers.put("X-St-Client-Devicemodel", DEVICE_MODEL);
        headers.put("X-St-Client-Os", "Android 14");
        headers.put("X-St-Correlation", UUID.randomUUID().toString());
        if (hasBody) headers.put("Content-Type", "application/json");
        return headers;
    }

    /** Synchronized over the request on purpose: tags are fetched side by side, and one token is enough. */
    private synchronized String accessToken(final boolean renew) throws IOException {
        final long now = this.clock.getAsLong();
        if (!renew && this.token != null && this.token.expiresAtMs - now > TOKEN_MARGIN_MS) {
            return this.token.accessToken;
        }
        if (this.refusal != null && now - this.refusedAtMs < REFUSED_PAUSE_MS) {
            throw this.refusal;
        }
        try {
            this.token = this.account.mintToken(this.grant);
            this.refusal = null;
            return this.token.accessToken;
        } catch (final SamsungException e) {
            if (e.kind() == SamsungException.Kind.SIGN_IN_REFUSED) {
                this.refusal = e;
                this.refusedAtMs = now;
            }
            throw e;
        }
    }

    // ---- JSON that may not be there ----

    private static JSONObject object(final JSONObject o, final String key) {
        final JSONObject value = o.optJSONObject(key);
        return value == null ? new JSONObject() : value;
    }

    private static List<JSONObject> objects(@Nullable final JSONArray array) {
        final List<JSONObject> out = new ArrayList<>();
        for (int i = 0; array != null && i < array.length(); i++) {
            final JSONObject o = array.optJSONObject(i);
            if (o != null) out.add(o);
        }
        return out;
    }
}
