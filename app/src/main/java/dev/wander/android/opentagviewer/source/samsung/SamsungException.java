package dev.wander.android.opentagviewer.source.samsung;

import java.io.IOException;

/** Why something asked of Samsung did not work, in the terms a caller has to act on. */
public final class SamsungException extends IOException {

    public enum Kind {
        /** Nobody is signed in to Samsung in this app. */
        NOT_SIGNED_IN,
        /** Samsung refused the stored sign-in; only signing in again helps. */
        SIGN_IN_REFUSED,
        /** The callback belongs to another sign-in, or is not one at all. */
        NOT_THIS_SIGN_IN,
        /** Network trouble or a busy server; trying later is the answer. */
        CONNECTION,
        /** Samsung answered, but not with what this app understands. */
        UNEXPECTED,
    }

    private final Kind kind;

    public SamsungException(final Kind kind, final String message) {
        super(message);
        this.kind = kind;
    }

    public SamsungException(final Kind kind, final String message, final Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return this.kind;
    }
}
