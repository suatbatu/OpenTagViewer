package dev.wander.android.opentagviewer.source.samsung;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import dev.wander.android.opentagviewer.data.model.BeaconLocationReport;
import dev.wander.android.opentagviewer.db.room.entity.LocationReport;

/** Listing, locating and ringing SmartTags. All ids and positions are made up. */
public class SmartThingsClientTest {
    private static final String DEVICES = "https://client.smartthings.com/devices";
    private static final String APPS = "https://api.smartthings.com/installedapps";
    private static final String EXECUTE = APPS + "/app-1/execute";
    private static final String AUTHORIZE = FakeSamsung.AUTH + "/auth/oauth2/v2/authorize";

    private final FakeSamsung samsung = new FakeSamsung();
    private final AtomicLong clock = new AtomicLong(FakeSamsung.NOW);
    private final SmartThingsClient client = new SmartThingsClient(this.samsung,
            new SamsungAccount(this.samsung, FakeSamsung.BASE64, this.clock::get),
            FakeSamsung.BASE64, this.clock::get, SamsungAccountTest.grant());

    @Before
    public void theFindAppIsInstalled() {
        this.samsung.answer(APPS, 200, "{\"items\":[{\"installedAppId\":\"tv\",\"ui\":{\"pluginId\":\"other\"}},"
                + "{\"installedAppId\":\"app-1\",\"ui\":{\"pluginId\":\"com.samsung.android.plugin.fme\"}}]}");
    }

    private static JSONObject tag(final String id, final String owner, final String... sharedWith)
            throws JSONException {
        final JSONArray members = new JSONArray();
        for (final String member : sharedWith) members.put(new JSONObject().put("saGuid", member));
        return new JSONObject().put("deviceId", id).put("label", "Name of " + id)
                .put("ocfDeviceType", "x.com.st.d.tag")
                .put("bleD2D", new JSONObject().put("metadata", new JSONObject()
                        .put("onboardedBy", new JSONObject().put("saGuid", owner))
                        .put("shareable", new JSONObject().put("enabled", sharedWith.length > 0).put("members", members))
                        .put("e2eEncryption", new JSONObject().put("enabled", false))));
    }

    private static JSONObject position(final Object latitude, final Object longitude, final long timeMs)
            throws JSONException {
        return new JSONObject().put("latitude", latitude).put("longitude", longitude)
                .put("accuracy", "12.6").put("lastUpdateTime", timeMs);
    }

    private static String located(final String id, final JSONObject... positions) throws JSONException {
        return new JSONObject().put("statusCode", 200).put("message", new JSONObject().put("items", new JSONArray()
                .put(new JSONObject().put("deviceId", "someone-elses").put("geolocations",
                        new JSONArray().put(position("1", "1", FakeSamsung.NOW))))
                .put(new JSONObject().put("deviceId", id).put("geolocations", new JSONArray(List.of(positions))))))
                .toString();
    }

    @Test
    public void listsTheAccountsOwnTagsAndThoseSharedWithIt() throws Exception {
        final JSONObject encrypted = tag("t4", "me");
        encrypted.getJSONObject("bleD2D").getJSONObject("metadata").getJSONObject("e2eEncryption").put("enabled", true);
        this.samsung.answer(DEVICES, request -> new SamsungHttp.Response(200, request.url.contains("page=2")
                ? new JSONObject().put("items", new JSONArray().put(encrypted)).toString()
                : new JSONObject().put("items", new JSONArray()
                        .put(tag("t1", "me")).put(tag("t2", "other")).put(tag("t3", "other", "me"))
                        .put(new JSONObject().put("deviceId", "tv").put("ocfDeviceType", "oic.d.tv"))
                        .put(JSONObject.NULL))
                .put("_links", new JSONObject().put("next", new JSONObject().put("href", DEVICES + "?page=2")))
                .toString()));

        final List<SmartTag> tags = this.client.tags();

        assertEquals(List.of("t1", "t3", "t4"), tags.stream().map(t -> t.id).collect(Collectors.toList()));
        assertEquals("Name of t1", tags.get(0).name);
        assertFalse(tags.get(0).encrypted);
        assertTrue(tags.get(2).encrypted);
        assertEquals("Bearer st-token", this.samsung.last().headers.get("Authorization"));
    }

    @Test
    public void theTokenIsNotSentToAnotherServerForTheNextPage() throws Exception {
        this.samsung.answer(DEVICES, 200, new JSONObject().put("items", new JSONArray().put(tag("t1", "me")))
                .put("_links", new JSONObject().put("next",
                        new JSONObject().put("href", "https://client.smartthings.com.evil.example/devices"))).toString());

        assertEquals(1, this.client.tags().size());
        assertTrue(this.samsung.last().url.startsWith(DEVICES));
    }

    @Test
    public void theNewestPositionOfTheTagAskedForIsTheLastOne() throws Exception {
        this.samsung.answer(EXECUTE, 200, located("t1",
                position("41.01", "28.97", 1000), position("41.02", "28.98", 3000), position("41.03", "28.99", 2000)));

        final BeaconLocationReport last = this.client.lastPosition("t1");

        assertEquals(3000, last.getTimestamp());
        assertEquals(41.02, last.getLatitude(), 1e-9);
        assertEquals(28.98, last.getLongitude(), 1e-9);
        assertEquals(13, last.getHorizontalAccuracy());
        assertEquals(LocationReport.PROVENANCE_SAMSUNG, last.getProvenance());
        final JSONObject asked = this.samsung.last().parameters();
        assertEquals("GET", asked.getString("method"));
        assertEquals("/trackers/geolocation", asked.getString("uri"));
        assertEquals("t1", asked.getString("stDids"));
        assertEquals("st-token", asked.getString("requesterToken"));
        assertTrue(asked.isNull("extraUri"));
    }

    @Test
    public void whatCannotBeDrawnIsNoPosition() throws Exception {
        this.samsung.answer(EXECUTE, 200, located("t1", position("ZW5jcnlwdGVk", "ZW5jcnlwdGVk", 1000),
                position("", "", 1000), position("0", "0", 1000), position("91", "0", 1000),
                position("NaN", "1", 1000), position("41", "28", 0)));
        assertNull(this.client.lastPosition("t1"));

        this.samsung.answer(EXECUTE, 200, "{\"statusCode\":200,\"message\":{\"items\":[]}}");
        assertNull(this.client.lastPosition("t1"));
        this.samsung.answer(EXECUTE, 200, "{\"statusCode\":200,\"message\":null}");
        assertNull(this.client.lastPosition("t1"));
    }

    @Test
    public void readsHistoryBetweenTheTwoTimes() throws Exception {
        // As text here, and with the other spelling: both are read
        this.samsung.answer(EXECUTE, 200, new JSONObject().put("statusCode", 200).put("message",
                new JSONObject().put("geoLocations", new JSONArray()
                        .put(position(41.0, 28.9, 5000)).put(position(41.1, 28.9, 6000))).toString()).toString());

        final List<BeaconLocationReport> history = this.client.history("t1", 4000, 9000);

        assertEquals(2, history.size());
        final JSONObject asked = this.samsung.last().parameters();
        assertEquals("/trackerapi", asked.getString("uri"));
        assertEquals("/trackers/t1/geolocations?order=asc&isSummary=false&startTime=4000&endTime=9000&limit=500",
                asked.getString("extraUri"));
    }

    @Test
    public void aFullPageOfHistoryIsFollowedByTheNext() throws Exception {
        this.samsung.answer(EXECUTE, request -> {
            final JSONArray page = new JSONArray();
            if (request.parameters().getString("extraUri").contains("startTime=501&")) {
                page.put(position("41", "28", 900));
            } else {
                for (int time = 1; time <= 500; time++) page.put(position("41", "28", time));
            }
            return new SamsungHttp.Response(200, new JSONObject().put("statusCode", 200)
                    .put("message", new JSONObject().put("geolocations", page)).toString());
        });

        assertEquals(501, this.client.history("t1", 0, 9000).size());
        assertEquals(2, this.samsung.to(EXECUTE).size());
    }

    @Test
    public void ringsAndStops() throws Exception {
        this.samsung.answer(EXECUTE, 200, "{\"statusCode\":200,\"message\":\"\"}");
        for (final boolean start : new boolean[]{true, false}) {
            this.client.ring("t1", start);
            final JSONObject asked = this.samsung.last().parameters();
            assertEquals("PUT", asked.getString("method"));
            assertEquals("/trackers/t1/ring", asked.getString("extraUri"));
            assertEquals("{\"command\":\"" + (start ? "start" : "stop") + "\"}", new String(
                    FakeSamsung.BASE64.decode(asked.getString("encodedBody")), StandardCharsets.UTF_8));
        }
    }

    @Test
    public void anInnerRefusalIsAnError() {
        this.samsung.answer(EXECUTE, 200, "{\"statusCode\":404,\"errorCode\":\"NotFound\"}");
        final SamsungException error = assertThrows(SamsungException.class, () -> this.client.ring("t1", true));
        assertEquals("SmartTag ring: status 404 NotFound", error.getMessage());
    }

    @Test
    public void oneTokenServesUntilItIsAboutToRunOut() throws Exception {
        this.samsung.answer(EXECUTE, 200, located("t1"));
        this.client.lastPosition("t1");
        this.client.lastPosition("t1");
        assertEquals(1, this.samsung.to(AUTHORIZE).size());
        assertEquals("The Find app is looked up once", 1, this.samsung.to(APPS).size());

        this.clock.addAndGet(86_400_000L - 5 * 60_000L);
        this.client.lastPosition("t1");
        assertEquals(2, this.samsung.to(AUTHORIZE).size());
    }

    @Test
    public void aRefusedTokenIsReplacedOnceInsideAndOutside() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        this.samsung.answer(EXECUTE, request -> calls.getAndIncrement() == 0
                ? new SamsungHttp.Response(401, "")
                : new SamsungHttp.Response(200, located("t1", position("41", "28", 1000))));
        assertEquals(1000, this.client.lastPosition("t1").getTimestamp());
        assertEquals(2, this.samsung.to(AUTHORIZE).size());

        calls.set(0);
        this.samsung.answer(EXECUTE, request -> new SamsungHttp.Response(200, calls.getAndIncrement() == 0
                ? "{\"statusCode\":401}" : located("t1", position("41", "28", 2000))));
        assertEquals(2000, this.client.lastPosition("t1").getTimestamp());
        assertEquals(3, this.samsung.to(AUTHORIZE).size());
        assertFalse(this.client.isRefused());
    }

    @Test
    public void aRefusedSignInIsLeftAloneForAWhile() throws Exception {
        this.samsung.answer(AUTHORIZE, 401, "");
        for (int refresh = 0; refresh < 5; refresh++) {
            assertEquals(SamsungException.Kind.SIGN_IN_REFUSED,
                    assertThrows(SamsungException.class, () -> this.client.lastPosition("t1")).kind());
        }
        assertEquals(1, this.samsung.to(AUTHORIZE).size());
        assertTrue(this.client.isRefused());

        this.samsung.answer(AUTHORIZE, 200, "{\"code\":\"st-code\"}").answer(EXECUTE, 200, located("t1"));
        this.clock.addAndGet(SmartThingsClient.REFUSED_PAUSE_MS);
        this.client.lastPosition("t1");
        assertFalse(this.client.isRefused());
    }

    @Test
    public void anAccountWithoutTheFindAppIsSaidSo() {
        this.samsung.answer(APPS, 200, "{\"items\":[]}");
        assertEquals("SmartThings Find is not set up on this Samsung account",
                assertThrows(SamsungException.class, () -> this.client.lastPosition("t1")).getMessage());
    }

    @Test
    public void theTimeZoneIsWrittenAsSamsungDoes() {
        assertEquals("UTC+03:00", SmartThingsClient.timeZoneOffset(3 * 3_600_000));
        assertEquals("UTC-03:30", SmartThingsClient.timeZoneOffset(-(3 * 3_600_000 + 30 * 60_000)));
        assertEquals("UTC+00:00", SmartThingsClient.timeZoneOffset(0));
    }
}
