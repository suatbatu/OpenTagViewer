package dev.wander.android.opentagviewer;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.databinding.DataBindingUtil;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.wander.android.opentagviewer.databinding.ActivitySamsungAccountBinding;
import dev.wander.android.opentagviewer.source.samsung.SamsungAccount;
import dev.wander.android.opentagviewer.source.samsung.SamsungTags;
import dev.wander.android.opentagviewer.ui.compat.WindowPaddingUtil;
import dev.wander.android.opentagviewer.ui.importing.ExternalDeviceImporter;

/**
 * Settings for Samsung SmartTags: signing in to the Samsung account, adding its tags, signing out.
 *
 * <p>The sign-in itself happens on Samsung's page in the browser, which ends by opening an
 * {@code ms-app://} address. The manifest claims that address for this activity, so the answer
 * arrives as an intent. Any app can send one: an answer that was not encrypted for the sign-in
 * started here is refused by {@link SamsungAccount#completeSignIn}.
 */
public class SamsungAccountActivity extends AppCompatActivity {
    private static final String TAG = SamsungAccountActivity.class.getSimpleName();

    /**
     * Makes the browser open the page as a tab over this app, which it may close again by itself.
     * The Custom Tabs protocol is only this extra, so it needs no library; a browser that does not
     * know it opens an ordinary tab.
     */
    private static final String EXTRA_CUSTOM_TABS_SESSION = "android.support.customtabs.extra.SESSION";

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private ActivitySamsungAccountBinding binding;
    private SamsungTags samsung;

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        this.samsung = new SamsungTags(this);

        this.binding = DataBindingUtil.setContentView(this, R.layout.activity_samsung_account);
        WindowPaddingUtil.insetForSystemBars(this.binding.getRoot());
        this.binding.setHandleClickBack(this::finish);
        if (this.getSupportActionBar() != null) {
            this.getSupportActionBar().hide();
        }
        this.binding.samsungSignOut.setOnClickListener(v -> {
            this.samsung.signOut();
            this.show(null);
        });

        this.show(null);
        this.handleSignInAnswer(this.getIntent());
    }

    @Override
    protected void onNewIntent(final Intent intent) {
        super.onNewIntent(intent);
        this.handleSignInAnswer(intent);
    }

    @Override
    protected void onDestroy() {
        this.io.shutdownNow();
        super.onDestroy();
    }

    /** @param busyWith what is under way, which replaces the buttons until it is over; or null */
    private void show(@Nullable final String busyWith) {
        final String signedInAs = this.samsung.signedInAs();
        final boolean busy = busyWith != null;

        if (busy) {
            this.binding.samsungStatus.setText(busyWith);
        } else {
            this.binding.samsungStatus.setText(signedInAs == null
                    ? this.getString(R.string.samsung_not_signed_in)
                    : this.getString(R.string.samsung_signed_in_as, signedInAs));
        }
        this.binding.samsungProgress.setVisibility(busy ? View.VISIBLE : View.GONE);
        this.binding.samsungPrimaryButton.setEnabled(!busy);
        this.binding.samsungPrimaryButton.setText(
                signedInAs == null ? R.string.samsung_sign_in : R.string.samsung_add_tags);
        this.binding.samsungPrimaryButton.setOnClickListener(v -> {
            if (this.samsung.isSignedIn()) {
                new ExternalDeviceImporter(this, this::backToTheMap).importFromSamsung();
            } else {
                this.startSignIn();
            }
        });
        this.binding.samsungSignOut.setVisibility(signedInAs == null || busy ? View.GONE : View.VISIBLE);
    }

    /** Cleared rather than returned to, so that it reads the device list again. */
    private void backToTheMap() {
        this.startActivity(new Intent(this, MapsActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
        this.finish();
    }

    private void startSignIn() {
        this.show(this.getString(R.string.samsung_opening_sign_in));
        this.io.execute(() -> {
            try {
                final String url = this.samsung.startSignIn(Locale.getDefault());
                this.runOnUiThread(() -> this.openInBrowser(url));
            } catch (final Exception e) {
                this.signInFailed(e);
            }
        });
    }

    private void openInBrowser(final String url) {
        if (this.isFinishing()) return;
        this.show(null);
        final Bundle customTab = new Bundle();
        customTab.putBinder(EXTRA_CUSTOM_TABS_SESSION, null);
        try {
            this.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).putExtras(customTab));
        } catch (final ActivityNotFoundException e) {
            Log.w(TAG, "No browser to sign in to Samsung with");
            Toast.makeText(this, R.string.no_app_to_open_a_link_with, Toast.LENGTH_LONG).show();
        }
    }

    private void handleSignInAnswer(@Nullable final Intent intent) {
        final String answer = intent == null ? null : intent.getDataString();
        if (!SamsungAccount.isCallback(answer)) return;
        // Good for one use: without this a rotated screen would try to use it again
        this.setIntent(new Intent(this, SamsungAccountActivity.class));

        this.show(this.getString(R.string.samsung_finishing_sign_in));
        this.io.execute(() -> {
            try {
                this.samsung.completeSignIn(answer);
                this.runOnUiThread(() -> {
                    if (this.isFinishing()) return;
                    this.show(null);
                    new ExternalDeviceImporter(this, this::backToTheMap).importFromSamsung();
                });
            } catch (final Exception e) {
                this.signInFailed(e);
            }
        });
    }

    /** From the background thread. */
    private void signInFailed(final Exception e) {
        // The message only: these are written to hold no token, a cause may
        Log.w(TAG, "Samsung sign-in failed: " + e.getMessage());
        this.runOnUiThread(() -> {
            if (this.isFinishing()) return;
            this.show(null);
            Toast.makeText(this, this.getString(R.string.samsung_sign_in_failed, e.getMessage()),
                    Toast.LENGTH_LONG).show();
        });
    }
}
