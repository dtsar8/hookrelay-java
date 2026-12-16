package io.javahook.domain;

/**
 * Delivery state machine:
 * <pre>
 * pending -&gt; in_flight -&gt; delivered
 *                       \-&gt; retry_scheduled -&gt; in_flight -&gt; ...
 *                       \-&gt; dlq (terminal, retries exhausted)
 * dlq --replay--&gt; pending (attempt_count reset)
 * dlq --purge---&gt; cancelled (terminal)
 * </pre>
 */
public enum DeliveryStatus {
    PENDING("pending"),
    IN_FLIGHT("in_flight"),
    RETRY_SCHEDULED("retry_scheduled"),
    DELIVERED("delivered"),
    DLQ("dlq"),
    CANCELLED("cancelled");

    private final String dbValue;

    DeliveryStatus(String dbValue) {
        this.dbValue = dbValue;
    }

    public String dbValue() {
        return dbValue;
    }

    public boolean isTerminal() {
        return this == DELIVERED || this == DLQ || this == CANCELLED;
    }

    public static DeliveryStatus fromDb(String value) {
        for (DeliveryStatus s : values()) {
            if (s.dbValue.equals(value)) return s;
        }
        throw new IllegalArgumentException("unknown delivery status: " + value);
    }
}
