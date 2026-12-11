package com.goodecho.app;

/** Logical retention only. No audio or storage is owned by this class. */
final class PersistenceGate {
    enum State { BUFFERING, PERSISTING, HOLD }
    static final int PRE_ROLL_SECONDS = 30;
    static final int HOLD_SECONDS = 60;
    static final int MAX_SECONDS = 120;

    private final long preRoll, hold;
    private State state = State.BUFFERING;
    private long activeAt, requestedFrom;
    private long eligibleFrom = -1;

    PersistenceGate(int preRollSeconds, int holdSeconds) {
        preRoll = seconds(preRollSeconds);
        hold = seconds(holdSeconds);
    }

    private static long seconds(int value) {
        return 16000L * Math.max(0, Math.min(MAX_SECONDS, value));
    }

    void observe(long arrival, long watermark, boolean speech, boolean allowed) {
        if (!allowed) eligibleFrom = -1;
        else if (eligibleFrom < 0) eligibleFrom = Math.max(0, arrival - 512);
        if (speech) {
            if (state == State.BUFFERING) requestedFrom = Math.max(0, arrival - 512 - preRoll);
            state = State.PERSISTING;
            activeAt = arrival;
        } else if (state != State.BUFFERING) {
            state = watermark >= activeAt + hold ? State.BUFFERING : State.HOLD;
        }
    }

    State state() { return state; }

    long permittedFrom() {
        return state == State.BUFFERING || eligibleFrom < 0 ? -1 : Math.max(eligibleFrom, requestedFrom);
    }
}
