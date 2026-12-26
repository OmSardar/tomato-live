package tech.omslabs.tomatolive.tracking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tech.omslabs.tomatolive.order.OrderStatus;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore.Position;
import tech.omslabs.tomatolive.tracking.TrackingReader.TrackingLocation;
import tech.omslabs.tomatolive.tracking.TrackingReader.TrackingSnapshot;

class EtaTest {

    private final EtaCalculator calculator = new EtaCalculator(20.0, 1.25, Duration.ofSeconds(120));

    @Test
    void computesAccurateSymmetricAndExtremeHaversineDistances() {
        assertEquals(0.0, EtaCalculator.haversineMeters(22.5726, 88.3639, 22.5726, 88.3639), 1e-6);

        // 1 degree latitude ~= 111.195 km on spherical Earth (R = 6,371,000 m)
        double oneDegLat = EtaCalculator.haversineMeters(0.0, 0.0, 1.0, 0.0);
        assertEquals(111_194.93, oneDegLat, 10.0);

        // Symmetry
        double d1 = EtaCalculator.haversineMeters(22.5726, 88.3639, 22.5800, 88.3700);
        double d2 = EtaCalculator.haversineMeters(22.5800, 88.3700, 22.5726, 88.3639);
        assertEquals(d1, d2, 1e-6);

        // Negative coordinates (Sydney to Buenos Aires)
        double negDist = EtaCalculator.haversineMeters(-33.8688, 151.2093, -34.6037, -58.3816);
        assertTrue(Double.isFinite(negDist) && negDist > 11_000_000.0 && negDist < 12_500_000.0);

        // Antipodal & extreme Redis GEO bounds must never produce NaN
        double extreme = EtaCalculator.haversineMeters(-85.05112878, -180.0, 85.05112878, 180.0);
        assertFalse(Double.isNaN(extreme));
        assertTrue(Double.isFinite(extreme));
        double antipodal = EtaCalculator.haversineMeters(0.0, 0.0, 0.0, 180.0);
        assertEquals(Math.PI * EtaCalculator.EARTH_RADIUS_METERS, antipodal, 1.0);
    }

    @Test
    void computesTwoSegmentReadyEtaAndSingleSegmentPickedUpEta() {
        double restLat = 22.5726;
        double restLng = 88.3639;
        double custLat = 22.5800;
        double custLng = 88.3700;
        Instant now = Instant.now();

        Position nearRider = new Position(22.5700, 88.3600, now);
        Position closerToCust = new Position(22.5780, 88.3680, now);
        Position fartherRider = new Position(22.5500, 88.3400, now);

        Long readyEta = calculator.estimateSeconds(
                OrderStatus.READY, true, nearRider, restLat, restLng, custLat, custLng);
        Long pickedUpSameSpot = calculator.estimateSeconds(
                OrderStatus.PICKED_UP, true, new Position(restLat, restLng, now), restLat, restLng, custLat, custLng);
        assertNotNull(readyEta);
        assertNotNull(pickedUpSameSpot);
        assertTrue(readyEta > pickedUpSameSpot + 120L);

        // Approaching destination reduces ETA; moving farther away increases ETA
        Long etaCloser = calculator.estimateSeconds(
                OrderStatus.PICKED_UP, true, closerToCust, restLat, restLng, custLat, custLng);
        Long etaFarther = calculator.estimateSeconds(
                OrderStatus.PICKED_UP, true, fartherRider, restLat, restLng, custLat, custLng);
        assertTrue(etaCloser < pickedUpSameSpot);
        assertTrue(etaFarther > pickedUpSameSpot);

        // Exact arrival -> 0 seconds for PICKED_UP, pickup buffer for READY at restaurant/customer
        assertEquals(0L, calculator.estimateSeconds(
                OrderStatus.PICKED_UP, true, new Position(custLat, custLng, now), restLat, restLng, custLat, custLng));
    }

    @Test
    void handlesTerminalUnassignedAndOfflineStatesAndEventPriority() {
        Position pos = new Position(22.5726, 88.3639, Instant.now());

        assertNull(calculator.estimateSeconds(OrderStatus.PLACED, false, null, 22.5, 88.3, 22.6, 88.4));
        assertNull(calculator.estimateSeconds(OrderStatus.ACCEPTED, false, null, 22.5, 88.3, 22.6, 88.4));
        assertNull(calculator.estimateSeconds(OrderStatus.READY, false, null, 22.5, 88.3, 22.6, 88.4));
        assertNull(calculator.estimateSeconds(OrderStatus.READY, true, null, 22.5, 88.3, 22.6, 88.4));
        assertNull(calculator.estimateSeconds(OrderStatus.PICKED_UP, true, null, 22.5, 88.3, 22.6, 88.4));
        assertEquals(0L, calculator.estimateSeconds(OrderStatus.DELIVERED, false, null, 22.5, 88.3, 22.6, 88.4));
        assertNull(calculator.estimateSeconds(OrderStatus.CANCELLED, false, pos, 22.5, 88.3, 22.6, 88.4));

        // Event change priority: status > assignment > location > null
        UUID oid = UUID.randomUUID();
        UUID r1 = UUID.randomUUID();
        Instant t1 = Instant.parse("2026-12-25T12:00:00Z");
        Instant t2 = Instant.parse("2026-12-25T12:00:05Z");
        TrackingSnapshot s1 = new TrackingSnapshot(oid, OrderStatus.READY, null, null, null, null);
        TrackingSnapshot s2 = new TrackingSnapshot(oid, OrderStatus.READY, r1, true, new TrackingLocation(22.5, 88.3, t1), 500L);
        TrackingSnapshot s3 = new TrackingSnapshot(oid, OrderStatus.READY, r1, true, new TrackingLocation(22.51, 88.31, t2), 450L);
        TrackingSnapshot s4 = new TrackingSnapshot(oid, OrderStatus.PICKED_UP, r1, true, new TrackingLocation(22.51, 88.31, t2), 300L);

        assertEquals("assignment", TrackingHub.detectEvent(s1, s2));
        assertEquals("location", TrackingHub.detectEvent(s2, s3));
        assertEquals("status", TrackingHub.detectEvent(s3, s4));
        assertNull(TrackingHub.detectEvent(s4, s4));
        assertEquals("status", TrackingHub.detectEvent(s1, s4)); // status wins over assignment+location
    }
}
