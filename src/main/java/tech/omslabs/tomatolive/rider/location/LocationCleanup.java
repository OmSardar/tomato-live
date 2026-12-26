package tech.omslabs.tomatolive.rider.location;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Bounded periodic cleanup of stale Redis GEO and heartbeat entries.
 * Never touches PostgreSQL rider rows, active assignments, or order statuses.
 */
@Component
public class LocationCleanup {

    private static final Logger log = LoggerFactory.getLogger(LocationCleanup.class);

    private final RiderLocationStore locationStore;

    public LocationCleanup(RiderLocationStore locationStore) {
        this.locationStore = locationStore;
    }

    @Scheduled(
            fixedDelayString = "${tomato.rider.cleanup-interval:15s}",
            initialDelayString = "${tomato.rider.cleanup-interval:15s}")
    public void purgeStaleLocations() {
        try {
            long removed = locationStore.cleanup();
            if (removed > 0) {
                log.debug("Cleaned up {} stale rider location entries from Redis", removed);
            }
        } catch (RuntimeException ex) {
            // Log exception type only so Redis host/credentials are never exposed.
            log.warn("Stale rider location cleanup skipped due to Redis error ({})", ex.getClass().getSimpleName());
        }
    }
}
