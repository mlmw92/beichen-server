package com.inspur.beichen.ops;

public final class OpsState {
    public static final String QUEUED = "queued";
    public static final String DELIVERED = "delivered";
    public static final String RUNNING = "running";
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";
    public static final String EXPIRED = "expired";
    public static final String CANCELLED = "cancelled";

    private OpsState() {
    }

    public static boolean terminal(String state) {
        return SUCCEEDED.equals(state) || FAILED.equals(state) || EXPIRED.equals(state) || CANCELLED.equals(state);
    }
}
