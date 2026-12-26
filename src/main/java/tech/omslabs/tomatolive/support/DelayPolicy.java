package tech.omslabs.tomatolive.support;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tech.omslabs.tomatolive.order.OrderStatus;

/**
 * Pure, deterministic operational delay classifier grounded in verified backend evidence.
 *
 * Preparation (15 min) and delivery (30 min) thresholds are configurable project assumptions,
 * not competition-guaranteed SLAs.
 */
@Component
public class DelayPolicy {

    public static final String NO_AVAILABLE_RIDER_CODE = "NO_AVAILABLE_RIDER";
    public static final String PAYMENT_PENDING_STATUS = "PENDING";

    public enum DelayReason {
        PAYMENT_PENDING,
        RESTAURANT_PREPARATION,
        NO_AVAILABLE_RIDER,
        RIDER_ACCEPTANCE_TIMEOUT,
        RIDER_OFFLINE,
        DELIVERY_DELAY,
        UNKNOWN
    }

    public enum RiderConnectivity {
        NOT_APPLICABLE,
        ONLINE,
        OFFLINE,
        UNAVAILABLE
    }

    public record DelayEvidence(
            OrderStatus status,
            String paymentStatus,
            boolean hasActiveAssignment,
            RiderConnectivity riderConnectivity,
            Long acceptedElapsedSeconds,
            Long pickedUpElapsedSeconds,
            String latestDispatchJobStatus,
            String latestDispatchError,
            long expiredOfferCount,
            boolean hasValidPendingOffer
    ) {
    }

    private final long prepDelayThresholdSeconds;
    private final long deliveryDelayThresholdSeconds;

    public DelayPolicy(
            @Value("${tomato.support.prep-delay-threshold:15m}") Duration prepDelayThreshold,
            @Value("${tomato.support.delivery-delay-threshold:30m}") Duration deliveryDelayThreshold) {
        if (prepDelayThreshold == null || prepDelayThreshold.isZero() || prepDelayThreshold.isNegative()) {
            throw new IllegalStateException("prep-delay-threshold must be positive.");
        }
        if (deliveryDelayThreshold == null || deliveryDelayThreshold.isZero() || deliveryDelayThreshold.isNegative()) {
            throw new IllegalStateException("delivery-delay-threshold must be positive.");
        }
        this.prepDelayThresholdSeconds = prepDelayThreshold.toSeconds();
        this.deliveryDelayThresholdSeconds = deliveryDelayThreshold.toSeconds();
    }

    /**
     * Precedence:
     *   1. DELIVERED or CANCELLED -> UNKNOWN
     *   2. Active assigned rider confirmed OFFLINE -> RIDER_OFFLINE (UNAVAILABLE from Redis outage is NOT offline)
     *   3. PLACED -> PAYMENT_PENDING if payment status is PENDING, else UNKNOWN
     *   4. ACCEPTED -> RESTAURANT_PREPARATION if acceptedElapsedSeconds >= prepDelayThresholdSeconds, else UNKNOWN
     *   5. READY -> unassigned & no active valid offer:
     *      - latest active/failed dispatch job recorded exact NO_AVAILABLE_RIDER -> NO_AVAILABLE_RIDER
     *      - else expired offer exists -> RIDER_ACCEPTANCE_TIMEOUT
     *      - else UNKNOWN
     *   6. PICKED_UP -> DELIVERY_DELAY if pickedUpElapsedSeconds >= deliveryDelayThresholdSeconds, else UNKNOWN
     */
    public DelayReason classify(DelayEvidence evidence) {
        if (evidence == null || evidence.status() == null) {
            return DelayReason.UNKNOWN;
        }
        OrderStatus status = evidence.status();

        // 1. Terminal orders never report active delays.
        if (status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED) {
            return DelayReason.UNKNOWN;
        }

        // 2. Confirmed offline assigned rider (Redis failures report UNAVAILABLE, never OFFLINE).
        if (evidence.hasActiveAssignment() && evidence.riderConnectivity() == RiderConnectivity.OFFLINE) {
            return DelayReason.RIDER_OFFLINE;
        }

        // 3. Payment awaiting confirmation.
        if (status == OrderStatus.PLACED) {
            return PAYMENT_PENDING_STATUS.equals(evidence.paymentStatus())
                    ? DelayReason.PAYMENT_PENDING
                    : DelayReason.UNKNOWN;
        }

        // 4. Restaurant preparation duration (missing or negative timestamps never claim delay).
        if (status == OrderStatus.ACCEPTED) {
            Long elapsed = evidence.acceptedElapsedSeconds();
            return elapsed != null && elapsed >= prepDelayThresholdSeconds
                    ? DelayReason.RESTAURANT_PREPARATION
                    : DelayReason.UNKNOWN;
        }

        // 5. Ready order waiting on rider assignment.
        if (status == OrderStatus.READY) {
            if (evidence.hasActiveAssignment() || evidence.hasValidPendingOffer()) {
                return DelayReason.UNKNOWN;
            }
            if (isRelevantNoRiderDispatch(evidence)) {
                return DelayReason.NO_AVAILABLE_RIDER;
            }
            if (evidence.expiredOfferCount() > 0) {
                return DelayReason.RIDER_ACCEPTANCE_TIMEOUT;
            }
            return DelayReason.UNKNOWN;
        }

        // 6. Post-pickup transit duration.
        if (status == OrderStatus.PICKED_UP) {
            Long elapsed = evidence.pickedUpElapsedSeconds();
            return elapsed != null && elapsed >= deliveryDelayThresholdSeconds
                    ? DelayReason.DELIVERY_DELAY
                    : DelayReason.UNKNOWN;
        }

        return DelayReason.UNKNOWN;
    }

    public long getPrepDelayThresholdSeconds() {
        return prepDelayThresholdSeconds;
    }

    public long getDeliveryDelayThresholdSeconds() {
        return deliveryDelayThresholdSeconds;
    }

    private static boolean isRelevantNoRiderDispatch(DelayEvidence evidence) {
        if (!NO_AVAILABLE_RIDER_CODE.equals(evidence.latestDispatchError())) {
            return false;
        }
        String jobStatus = evidence.latestDispatchJobStatus();
        return "PENDING".equals(jobStatus) || "PROCESSING".equals(jobStatus) || "FAILED".equals(jobStatus);
    }
}
