package tech.omslabs.tomatolive.support;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import tech.omslabs.tomatolive.order.OrderStatus;
import tech.omslabs.tomatolive.support.DelayPolicy.DelayEvidence;
import tech.omslabs.tomatolive.support.DelayPolicy.DelayReason;
import tech.omslabs.tomatolive.support.DelayPolicy.RiderConnectivity;

class DelayPolicyTest {

    private final DelayPolicy policy = new DelayPolicy(Duration.ofMinutes(15), Duration.ofMinutes(30));

    @Test
    void classifiesPaymentPendingAndPreparationBoundaries() {
        assertEquals(DelayReason.PAYMENT_PENDING, policy.classify(new DelayEvidence(
                OrderStatus.PLACED, "PENDING", false, RiderConnectivity.NOT_APPLICABLE,
                null, null, null, null, 0, false)));

        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.PLACED, "SUCCEEDED", false, RiderConnectivity.NOT_APPLICABLE,
                null, null, null, null, 0, false)));

        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.PLACED, null, false, RiderConnectivity.NOT_APPLICABLE,
                null, null, null, null, 0, false)));

        // Prep threshold exact boundary: 899 -> UNKNOWN, 900 -> RESTAURANT_PREPARATION
        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.ACCEPTED, "SUCCEEDED", false, RiderConnectivity.NOT_APPLICABLE,
                899L, null, null, null, 0, false)));
        assertEquals(DelayReason.RESTAURANT_PREPARATION, policy.classify(new DelayEvidence(
                OrderStatus.ACCEPTED, "SUCCEEDED", false, RiderConnectivity.NOT_APPLICABLE,
                900L, null, null, null, 0, false)));

        // Missing or negative acceptance elapsed time -> UNKNOWN
        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.ACCEPTED, "SUCCEEDED", false, RiderConnectivity.NOT_APPLICABLE,
                null, null, null, null, 0, false)));
        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.ACCEPTED, "SUCCEEDED", false, RiderConnectivity.NOT_APPLICABLE,
                -10L, null, null, null, 0, false)));
    }

    @Test
    void classifiesReadyDispatchAndOfferEvidenceWithSupersedingRules() {
        // Exact NO_AVAILABLE_RIDER on live/failed job
        assertEquals(DelayReason.NO_AVAILABLE_RIDER, policy.classify(new DelayEvidence(
                OrderStatus.READY, "SUCCEEDED", false, RiderConnectivity.NOT_APPLICABLE,
                1000L, null, "PENDING", "NO_AVAILABLE_RIDER", 0, false)));

        // Non-NO_AVAILABLE_RIDER dispatch errors must NOT be misclassified as NO_AVAILABLE_RIDER
        for (String otherError : new String[]{"REDIS_UNAVAILABLE", "CANDIDATE_UNAVAILABLE", "WORKER_ERROR", "RETRY"}) {
            assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                    OrderStatus.READY, "SUCCEEDED", false, RiderConnectivity.NOT_APPLICABLE,
                    1000L, null, "PENDING", otherError, 0, false)));
        }

        // Expired offer with no active valid offer -> RIDER_ACCEPTANCE_TIMEOUT
        assertEquals(DelayReason.RIDER_ACCEPTANCE_TIMEOUT, policy.classify(new DelayEvidence(
                OrderStatus.READY, "SUCCEEDED", false, RiderConnectivity.NOT_APPLICABLE,
                1000L, null, "PENDING", null, 1, false)));

        // Expired offer superseded by a newer valid pending offer -> UNKNOWN
        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.READY, "SUCCEEDED", false, RiderConnectivity.NOT_APPLICABLE,
                1000L, null, "PENDING", null, 1, true)));

        // Previous NO_AVAILABLE_RIDER and expired offer superseded by active online assignment -> UNKNOWN
        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.READY, "SUCCEEDED", true, RiderConnectivity.ONLINE,
                1000L, null, "PENDING", "NO_AVAILABLE_RIDER", 2, false)));

        // NO_AVAILABLE_RIDER takes precedence over expired offers on latest search
        assertEquals(DelayReason.NO_AVAILABLE_RIDER, policy.classify(new DelayEvidence(
                OrderStatus.READY, "SUCCEEDED", false, RiderConnectivity.NOT_APPLICABLE,
                1000L, null, "PENDING", "NO_AVAILABLE_RIDER", 2, false)));
    }

    @Test
    void enforcesOfflineVsRedisUnavailableDeliveryThresholdsAndTerminalPrecedence() {
        // Confirmed offline assigned rider takes precedence over READY/PICKED_UP delays
        assertEquals(DelayReason.RIDER_OFFLINE, policy.classify(new DelayEvidence(
                OrderStatus.READY, "SUCCEEDED", true, RiderConnectivity.OFFLINE,
                2000L, null, "COMPLETED", "NO_AVAILABLE_RIDER", 3, false)));
        assertEquals(DelayReason.RIDER_OFFLINE, policy.classify(new DelayEvidence(
                OrderStatus.PICKED_UP, "SUCCEEDED", true, RiderConnectivity.OFFLINE,
                3000L, 2500L, "COMPLETED", null, 0, false)));

        // Redis outage (UNAVAILABLE) MUST NOT be classified as RIDER_OFFLINE
        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.READY, "SUCCEEDED", true, RiderConnectivity.UNAVAILABLE,
                2000L, null, "COMPLETED", null, 0, false)));
        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.PICKED_UP, "SUCCEEDED", true, RiderConnectivity.UNAVAILABLE,
                2000L, 600L, "COMPLETED", null, 0, false)));

        // Delivery threshold exact boundary: 1799 -> UNKNOWN, 1800 -> DELIVERY_DELAY
        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.PICKED_UP, "SUCCEEDED", true, RiderConnectivity.ONLINE,
                2000L, 1799L, "COMPLETED", null, 0, false)));
        assertEquals(DelayReason.DELIVERY_DELAY, policy.classify(new DelayEvidence(
                OrderStatus.PICKED_UP, "SUCCEEDED", true, RiderConnectivity.ONLINE,
                2000L, 1800L, "COMPLETED", null, 0, false)));

        // Missing pickup timestamp -> UNKNOWN
        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.PICKED_UP, "SUCCEEDED", true, RiderConnectivity.ONLINE,
                2000L, null, "COMPLETED", null, 0, false)));

        // Terminal orders always UNKNOWN even with historical delay evidence
        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.DELIVERED, "SUCCEEDED", false, RiderConnectivity.OFFLINE,
                5000L, 4000L, "COMPLETED", "NO_AVAILABLE_RIDER", 3, false)));
        assertEquals(DelayReason.UNKNOWN, policy.classify(new DelayEvidence(
                OrderStatus.CANCELLED, "PENDING", false, RiderConnectivity.OFFLINE,
                5000L, 4000L, "CANCELLED", "NO_AVAILABLE_RIDER", 3, false)));
    }
}
