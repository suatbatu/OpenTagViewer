package dev.wander.android.opentagviewer.ble;

import android.content.Context;
import android.util.Log;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import dev.wander.android.opentagviewer.source.ExternalAccessory;
import dev.wander.android.opentagviewer.source.samsung.SamsungTags;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Observable;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.schedulers.Schedulers;

/**
 * Rings a Samsung SmartTag. Not over this phone's Bluetooth, unlike everything else in this
 * package: the request goes to Samsung, and a Galaxy phone or tablet near the tag passes it on.
 * So the tag can be far from this phone, and SUCCESS means that Samsung took the request, not
 * that anything is sounding.
 *
 * <p>Same contract as {@link BleAccessorySoundTrigger}: progress updates, exactly one DONE, never
 * an error.
 */
public final class SamsungRingTrigger implements AccessorySoundTrigger {
    private static final String TAG = SamsungRingTrigger.class.getSimpleName();
    /** {@link BleSoundTriggerResult#getProtocol()} for a ring asked of Samsung. */
    public static final String PROTOCOL = "SmartThings";

    /** A single ring is told to stop after this long; left alone a tag goes on for minutes. */
    static final long SINGLE_RING_S = 30;
    static final long RETRY_AFTER_S = 20;

    /** The one call this makes. Real: {@link SamsungTags#ring}. */
    interface Ringer {
        void ring(String tagId, boolean start) throws Exception;
    }

    private final Function<Context, Ringer> ringers;
    private final Scheduler scheduler;

    public SamsungRingTrigger() {
        this(context -> new SamsungTags(context)::ring, Schedulers.io());
    }

    /** For the JVM tests. */
    SamsungRingTrigger(final Function<Context, Ringer> ringers, final Scheduler scheduler) {
        this.ringers = ringers;
        this.scheduler = scheduler;
    }

    @Override
    public Observable<BleSoundTriggerUpdate> playSound(final Context context, final String accessoryJson) {
        return this.start(context, accessoryJson).doOnNext(update -> {
            if (!succeeded(update)) return;
            // On its own rather than part of this stream, which ends when the screen is closed
            final var async = Completable.timer(SINGLE_RING_S, TimeUnit.SECONDS, this.scheduler)
                    .andThen(this.stopSound(context, accessoryJson))
                    .subscribe();
        });
    }

    /** Asked once: the tag sounds until told to stop, and asking again would restart it. */
    @Override
    public Observable<BleSoundTriggerUpdate> playSoundContinuously(final Context context, final String accessoryJson) {
        return this.start(context, accessoryJson).concatMap(update -> {
            if (succeeded(update)) return Observable.just(update).concatWith(Observable.never());
            return Observable.just(update);
        }).repeatWhen(completed -> completed.delay(RETRY_AFTER_S, TimeUnit.SECONDS, this.scheduler));
    }

    @Override
    public Completable stopSound(final Context context, final String accessoryJson) {
        return Completable.fromAction(() ->
                        this.ringers.apply(context).ring(ExternalAccessory.samsungId(accessoryJson), false))
                .doOnError(e -> Log.w(TAG, "Could not stop a SmartTag: " + e.getMessage()))
                .onErrorComplete()
                .subscribeOn(this.scheduler);
    }

    private Observable<BleSoundTriggerUpdate> start(final Context context, final String accessoryJson) {
        return Observable.just(BleSoundTriggerUpdate.progress(BleSoundTriggerPhase.TRIGGERING))
                .concatWith(Observable.fromCallable(() -> {
                    try {
                        this.ringers.apply(context).ring(ExternalAccessory.samsungId(accessoryJson), true);
                        return done(BleSoundTriggerStatus.SUCCESS, null);
                    } catch (final Exception e) {
                        Log.w(TAG, "Could not ring a SmartTag: " + e.getMessage());
                        return done(BleSoundTriggerStatus.FAILED, reason(e));
                    }
                }).subscribeOn(this.scheduler));
    }

    private static String reason(final Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private static boolean succeeded(final BleSoundTriggerUpdate update) {
        return update.getPhase() == BleSoundTriggerPhase.DONE
                && update.getResult().getStatus() == BleSoundTriggerStatus.SUCCESS;
    }

    private static BleSoundTriggerUpdate done(final BleSoundTriggerStatus status, final String message) {
        return BleSoundTriggerUpdate.done(new BleSoundTriggerResult(
                status, status == BleSoundTriggerStatus.SUCCESS ? PROTOCOL : null, message));
    }
}
