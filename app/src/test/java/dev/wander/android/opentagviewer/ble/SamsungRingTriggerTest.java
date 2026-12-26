package dev.wander.android.opentagviewer.ble;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import dev.wander.android.opentagviewer.source.ExternalAccessory;
import io.reactivex.rxjava3.observers.TestObserver;
import io.reactivex.rxjava3.schedulers.TestScheduler;

/** Ringing a SmartTag: what is asked of Samsung, and when it is told to stop. */
public class SamsungRingTriggerTest {
    private static final String KEYS = ExternalAccessory.newSamsung("t1", "Keys");

    private final TestScheduler time = new TestScheduler();
    private final List<String> asked = new ArrayList<>();
    private boolean offline;
    private final SamsungRingTrigger trigger = new SamsungRingTrigger(context -> (tagId, start) -> {
        this.asked.add((start ? "start " : "stop ") + tagId);
        if (this.offline) throw new IOException("SmartTag ring: HTTP 503");
    }, this.time);

    @Test
    public void aSingleRingIsStoppedEvenAfterTheScreenIsClosed() {
        final TestObserver<BleSoundTriggerUpdate> screen = this.trigger.playSound(null, KEYS).test();
        this.time.triggerActions();

        screen.assertValueCount(2).assertComplete();
        final BleSoundTriggerResult result = screen.values().get(1).getResult();
        assertEquals(BleSoundTriggerStatus.SUCCESS, result.getStatus());
        assertTrue(result.wasOnlyRequested());
        assertEquals(List.of("start t1"), this.asked);

        screen.dispose();
        this.time.advanceTimeBy(SamsungRingTrigger.SINGLE_RING_S, TimeUnit.SECONDS);
        assertEquals(List.of("start t1", "stop t1"), this.asked);
    }

    @Test
    public void ringingOnIsAskedForOnceAndStoppedByHand() {
        final TestObserver<BleSoundTriggerUpdate> card = this.trigger.playSoundContinuously(null, KEYS).test();
        this.time.advanceTimeBy(10, TimeUnit.MINUTES);

        card.assertNotComplete().assertValueCount(2);
        assertTrue(card.values().get(1).getResult().hasStopCommand());
        assertEquals(List.of("start t1"), this.asked);

        card.dispose();
        this.trigger.stopSound(null, KEYS).test();
        this.time.triggerActions();
        assertEquals(List.of("start t1", "stop t1"), this.asked);
    }

    @Test
    public void aFailureSaysWhyAndIsTriedAgain() {
        this.offline = true;
        final TestObserver<BleSoundTriggerUpdate> card = this.trigger.playSoundContinuously(null, KEYS).test();
        this.time.triggerActions();
        final BleSoundTriggerResult result = card.values().get(1).getResult();
        assertEquals(BleSoundTriggerStatus.FAILED, result.getStatus());
        assertEquals("SmartTag ring: HTTP 503", result.getMessage());
        assertFalse(result.hasStopCommand());

        this.offline = false;
        this.time.advanceTimeBy(SamsungRingTrigger.RETRY_AFTER_S, TimeUnit.SECONDS);
        card.assertNoErrors().assertValueCount(4);
        assertEquals(BleSoundTriggerStatus.SUCCESS, card.values().get(3).getResult().getStatus());
    }

    @Test
    public void aFailedStopIsNotAnError() {
        this.offline = true;
        final TestObserver<Void> stop = this.trigger.stopSound(null, KEYS).test();
        this.time.triggerActions();
        stop.assertComplete().assertNoErrors();
    }
}
