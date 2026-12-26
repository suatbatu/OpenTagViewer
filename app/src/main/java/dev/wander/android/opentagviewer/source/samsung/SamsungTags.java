package dev.wander.android.opentagviewer.source.samsung;

import android.content.Context;
import android.util.Log;

import androidx.annotation.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.wander.android.opentagviewer.data.model.BeaconLocationReport;
import dev.wander.android.opentagviewer.source.ExtraSourcesSettings;

/**
 * The SmartTags of the Samsung account signed in to in this app: the stored sign-in, and one
 * {@link SmartThingsClient} for it that every screen shares, so its token is minted once.
 */
public final class SamsungTags {
    private static final String TAG = SamsungTags.class.getSimpleName();

    /** The client of the stored grant, and that grant as stored, to notice when it changes. */
    @Nullable
    private static SmartThingsClient client;
    @Nullable
    private static String clientsGrant;
    /** Said once per refusal, not on every refresh of every tag. */
    private static final AtomicBoolean REFUSAL_TOLD = new AtomicBoolean(false);

    private final ExtraSourcesSettings settings;

    public SamsungTags(final Context context) {
        this.settings = new ExtraSourcesSettings(context);
    }

    // ---- the sign-in ----

    public boolean isSignedIn() {
        return this.grant() != null;
    }

    /** Who is signed in, or null. */
    @Nullable
    public String signedInAs() {
        final SamsungAccount.Grant grant = this.grant();
        return grant == null ? null : grant.loginId();
    }

    @Nullable
    private SamsungAccount.Grant grant() {
        return SamsungAccount.Grant.fromJson(this.settings.get(ExtraSourcesSettings.SAMSUNG_GRANT));
    }

    /** Returns the address of Samsung's sign-in page. Blocking. */
    public String startSignIn(final Locale locale) throws IOException {
        final SamsungAccount.SignIn signIn = new SamsungAccount().startSignIn(
                locale, this.settings.get(ExtraSourcesSettings.SAMSUNG_DEVICE_ID));
        // Stored, not held: Android may well end this process while the browser is in front
        this.settings.put(ExtraSourcesSettings.SAMSUNG_DEVICE_ID, signIn.pending.deviceId);
        this.settings.put(ExtraSourcesSettings.SAMSUNG_PENDING, signIn.pending.toJson());
        return signIn.url;
    }

    /** Finishes the sign-in with the address Samsung sent the browser to. Blocking. */
    public void completeSignIn(final String callback) throws IOException {
        final SamsungAccount.Pending pending = SamsungAccount.Pending.fromJson(
                this.settings.get(ExtraSourcesSettings.SAMSUNG_PENDING));
        if (pending == null) {
            throw new SamsungException(SamsungException.Kind.NOT_THIS_SIGN_IN, "No sign-in was started here");
        }
        final SamsungAccount.Grant grant = new SamsungAccount().completeSignIn(pending, callback);
        this.settings.put(ExtraSourcesSettings.SAMSUNG_GRANT, grant.toJson());
        this.settings.put(ExtraSourcesSettings.SAMSUNG_PENDING, "");
        REFUSAL_TOLD.set(false);
    }

    /** Forgets the sign-in on this phone. The tags already added stay, with what was stored of them. */
    public void signOut() {
        this.settings.put(ExtraSourcesSettings.SAMSUNG_GRANT, "");
        this.settings.put(ExtraSourcesSettings.SAMSUNG_PENDING, "");
        synchronized (SamsungTags.class) {
            client = null;
            clientsGrant = null;
        }
    }

    /** True once after Samsung refused the stored sign-in, for the screen that has to say so. */
    public static boolean refusalToTell() {
        final SmartThingsClient current;
        synchronized (SamsungTags.class) {
            current = client;
        }
        return current != null && current.isRefused() && REFUSAL_TOLD.compareAndSet(false, true);
    }

    private SmartThingsClient client() throws SamsungException {
        final String stored = this.settings.get(ExtraSourcesSettings.SAMSUNG_GRANT);
        final SamsungAccount.Grant grant = SamsungAccount.Grant.fromJson(stored);
        if (grant == null) {
            throw new SamsungException(SamsungException.Kind.NOT_SIGNED_IN, "Not signed in to Samsung");
        }
        synchronized (SamsungTags.class) {
            if (client == null || !stored.equals(clientsGrant)) {
                client = new SmartThingsClient(SamsungHttp.REAL, new SamsungAccount(),
                        SamsungAccount.Codec.ANDROID, System::currentTimeMillis, grant);
                clientsGrant = stored;
            }
            return client;
        }
    }

    // ---- the tags. All blocking ----

    public List<SmartTag> tags() throws IOException {
        return this.client().tags();
    }

    @Nullable
    public BeaconLocationReport lastPosition(final String tagId) throws IOException {
        return this.client().lastPosition(tagId);
    }

    public List<BeaconLocationReport> history(final String tagId, final long fromMs, final long toMs) {
        try {
            return this.client().history(tagId, fromMs, toMs);
        } catch (final IOException e) {
            // Extra to the last position, which is what the map is for: do without
            Log.w(TAG, "No history for a SmartTag: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    public void ring(final String tagId, final boolean start) throws IOException {
        this.client().ring(tagId, start);
    }
}
