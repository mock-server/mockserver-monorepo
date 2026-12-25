package org.mockserver.matchers;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.mockserver.model.ObjectWithReflectiveEqualsHashCodeToString;
import org.mockserver.time.TimeService;

import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * @author jamesdbloom
 */
public class TimeToLive extends ObjectWithReflectiveEqualsHashCodeToString {

    private static final String[] EXCLUDED_FIELDS = {"endDate", "endDateFixed"};
    private static final TimeToLive TIME_TO_LIVE_UNLIMITED = new TimeToLive(null, null, true) {
        public boolean stillAlive() {
            return true;
        }
    };

    private int hashCode;
    private final TimeUnit timeUnit;
    private final Long timeToLive;
    private final boolean unlimited;
    private long endDate;
    private boolean endDateFixed;

    private TimeToLive(TimeUnit timeUnit, Long timeToLive, boolean unlimited) {
        this.timeUnit = timeUnit;
        this.timeToLive = timeToLive;
        this.unlimited = unlimited;
        if (!unlimited) {
            endDate = TimeService.currentTimeMillis() + timeUnit.toMillis(timeToLive);
        }
    }

    public static TimeToLive unlimited() {
        return TIME_TO_LIVE_UNLIMITED;
    }

    public static TimeToLive exactly(TimeUnit timeUnit, Long timeToLive) {
        return new TimeToLive(timeUnit, timeToLive, false);
    }

    public TimeUnit getTimeUnit() {
        return timeUnit;
    }

    public Long getTimeToLive() {
        return timeToLive;
    }

    @JsonIgnore
    public long getEndDate() {
        return endDate;
    }

    /**
     * Sets the absolute expiry, in epoch milliseconds, which wins over the one computed from the duration.
     */
    public TimeToLive setEndDate(long endDate) {
        this.endDate = endDate;
        this.endDateFixed = true;
        return this;
    }

    /**
     * Keeps the expiry computed from the duration as the absolute one. The server calls this as it stores an
     * expectation, so the expectation's JSON carries {@code endDate} from then on; a model built in a client
     * leaves it out, and the server computes the expiry when it receives the expectation.
     */
    public TimeToLive fixEndDate() {
        if (!unlimited) {
            this.endDateFixed = true;
        }
        return this;
    }

    /**
     * @return true once the absolute expiry is set or fixed, so it is written with the expectation
     */
    @JsonIgnore
    public boolean isEndDateFixed() {
        return endDateFixed;
    }

    public boolean isUnlimited() {
        return unlimited;
    }

    public boolean stillAlive() {
        return unlimited || isAfterNow(endDate);
    }

    private boolean isAfterNow(long date) {
        return date > TimeService.currentTimeMillis();
    }

    @Override
    @JsonIgnore
    protected String[] fieldsExcludedFromEqualsAndHashCode() {
        return EXCLUDED_FIELDS;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        if (hashCode() != o.hashCode()) {
            return false;
        }
        TimeToLive that = (TimeToLive) o;
        return unlimited == that.unlimited &&
            timeUnit == that.timeUnit &&
            Objects.equals(timeToLive, that.timeToLive);
    }

    @Override
    public int hashCode() {
        if (hashCode == 0) {
            hashCode = Objects.hash(timeUnit, timeToLive, unlimited);
        }
        return hashCode;
    }
}
