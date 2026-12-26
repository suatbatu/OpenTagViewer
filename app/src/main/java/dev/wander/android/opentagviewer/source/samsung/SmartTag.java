package dev.wander.android.opentagviewer.source.samsung;

/** A SmartTag as the account's device list describes it. */
public final class SmartTag {
    public final String id;
    public final String name;
    /**
     * End-to-end encryption is on: its positions arrive encrypted with a PIN this app does not
     * have, so it can be rung but not located.
     */
    public final boolean encrypted;

    SmartTag(final String id, final String name, final boolean encrypted) {
        this.id = id;
        this.name = name;
        this.encrypted = encrypted;
    }
}
