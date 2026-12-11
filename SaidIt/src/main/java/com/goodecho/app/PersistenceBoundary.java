package com.goodecho.app;

/** Worker-owned policy. A recorder opened under an earlier boundary is never eligible. */
final class PersistenceBoundary {
    private volatile boolean allowed;
    private long generation;

    PersistenceBoundary(boolean allowed) { this.allowed = allowed; }

    void change(boolean allowed) {
        this.allowed = allowed;
        generation++;
    }

    boolean isAllowed() { return allowed; }
    long generation() { return generation; }

    boolean canPersist(long recorderGeneration) {
        return allowed && recorderGeneration == generation;
    }
}
