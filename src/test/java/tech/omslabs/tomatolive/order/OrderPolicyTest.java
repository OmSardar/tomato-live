package tech.omslabs.tomatolive.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;
import tech.omslabs.tomatolive.order.CreateOrderRequest.DeliveryLocation;
import tech.omslabs.tomatolive.order.CreateOrderRequest.OrderItemRequest;
import tech.omslabs.tomatolive.order.OrderTransitionPolicy.TransitionOutcome;

class OrderPolicyTest {

    private static final UUID ORDER_ID = UUID.randomUUID();
    private static final UUID CUSTOMER_ID = UUID.randomUUID();
    private static final UUID OTHER_CUSTOMER_ID = UUID.randomUUID();
    private static final UUID RESTAURANT_ID = UUID.randomUUID();
    private static final UUID OTHER_RESTAURANT_ID = UUID.randomUUID();
    private static final UUID RIDER_ID = UUID.randomUUID();
    private static final UUID OTHER_RIDER_ID = UUID.randomUUID();

    private static final Identity OWNER_CUSTOMER = new Identity(UUID.randomUUID(), CUSTOMER_ID, Role.CUSTOMER);
    private static final Identity OTHER_CUSTOMER = new Identity(UUID.randomUUID(), OTHER_CUSTOMER_ID, Role.CUSTOMER);
    private static final Identity OWNER_RESTAURANT = new Identity(UUID.randomUUID(), RESTAURANT_ID, Role.RESTAURANT);
    private static final Identity OTHER_RESTAURANT = new Identity(UUID.randomUUID(), OTHER_RESTAURANT_ID, Role.RESTAURANT);
    private static final Identity ASSIGNED_RIDER = new Identity(UUID.randomUUID(), RIDER_ID, Role.RIDER);
    private static final Identity OTHER_RIDER = new Identity(UUID.randomUUID(), OTHER_RIDER_ID, Role.RIDER);
    private static final Identity ADMIN = new Identity(UUID.randomUUID(), UUID.randomUUID(), Role.ADMIN);

    private static Order sampleOrder(OrderStatus status, String paymentStatus, UUID activeRiderId) {
        Instant now = Instant.now();
        return new Order(
                ORDER_ID, CUSTOMER_ID, RESTAURANT_ID, status, 55000L, "INR",
                paymentStatus, activeRiderId, 22.5726, 88.3639,
                now, now, null, null, null, null, null);
    }

    @Test
    void allowsExactLegalTransitionMatrixAndRejectsAllOthers() {
        assertTrue(OrderTransitionPolicy.isLegalTransition(OrderStatus.PLACED, OrderStatus.ACCEPTED));
        assertTrue(OrderTransitionPolicy.isLegalTransition(OrderStatus.PLACED, OrderStatus.CANCELLED));
        assertTrue(OrderTransitionPolicy.isLegalTransition(OrderStatus.ACCEPTED, OrderStatus.READY));
        assertTrue(OrderTransitionPolicy.isLegalTransition(OrderStatus.ACCEPTED, OrderStatus.CANCELLED));
        assertTrue(OrderTransitionPolicy.isLegalTransition(OrderStatus.READY, OrderStatus.PICKED_UP));
        assertTrue(OrderTransitionPolicy.isLegalTransition(OrderStatus.READY, OrderStatus.CANCELLED));
        assertTrue(OrderTransitionPolicy.isLegalTransition(OrderStatus.PICKED_UP, OrderStatus.DELIVERED));

        // Skipped, reversed, duplicate, and terminal transitions
        assertFalse(OrderTransitionPolicy.isLegalTransition(OrderStatus.PLACED, OrderStatus.READY));
        assertFalse(OrderTransitionPolicy.isLegalTransition(OrderStatus.PLACED, OrderStatus.PICKED_UP));
        assertFalse(OrderTransitionPolicy.isLegalTransition(OrderStatus.PLACED, OrderStatus.DELIVERED));
        assertFalse(OrderTransitionPolicy.isLegalTransition(OrderStatus.ACCEPTED, OrderStatus.PLACED));
        assertFalse(OrderTransitionPolicy.isLegalTransition(OrderStatus.ACCEPTED, OrderStatus.PICKED_UP));
        assertFalse(OrderTransitionPolicy.isLegalTransition(OrderStatus.READY, OrderStatus.READY));
        assertFalse(OrderTransitionPolicy.isLegalTransition(OrderStatus.READY, OrderStatus.ACCEPTED));
        assertFalse(OrderTransitionPolicy.isLegalTransition(OrderStatus.READY, OrderStatus.DELIVERED));
        assertFalse(OrderTransitionPolicy.isLegalTransition(OrderStatus.PICKED_UP, OrderStatus.CANCELLED));
        assertFalse(OrderTransitionPolicy.isLegalTransition(OrderStatus.PICKED_UP, OrderStatus.READY));

        for (OrderStatus target : OrderStatus.values()) {
            assertFalse(OrderTransitionPolicy.isLegalTransition(OrderStatus.DELIVERED, target));
            assertFalse(OrderTransitionPolicy.isLegalTransition(OrderStatus.CANCELLED, target));
            assertFalse(OrderTransitionPolicy.isLegalTransition(target, OrderStatus.PLACED));
        }
    }

    @Test
    void enforcesHappyPathRolesAndPaymentPrecondition() {
        Order placedPaid = sampleOrder(OrderStatus.PLACED, "SUCCEEDED", null);
        assertEquals(TransitionOutcome.APPLY,
                OrderTransitionPolicy.validateTransition(placedPaid, OrderStatus.ACCEPTED, OWNER_RESTAURANT, false, false));

        Order accepted = sampleOrder(OrderStatus.ACCEPTED, "SUCCEEDED", null);
        assertEquals(TransitionOutcome.APPLY,
                OrderTransitionPolicy.validateTransition(accepted, OrderStatus.READY, OWNER_RESTAURANT, false, false));

        Order readyAssigned = sampleOrder(OrderStatus.READY, "SUCCEEDED", RIDER_ID);
        assertEquals(TransitionOutcome.APPLY,
                OrderTransitionPolicy.validateTransition(readyAssigned, OrderStatus.PICKED_UP, ASSIGNED_RIDER, true, true));

        Order pickedUpAssigned = sampleOrder(OrderStatus.PICKED_UP, "SUCCEEDED", RIDER_ID);
        assertEquals(TransitionOutcome.APPLY,
                OrderTransitionPolicy.validateTransition(pickedUpAssigned, OrderStatus.DELIVERED, ASSIGNED_RIDER, true, true));

        // Duplicate DELIVERED by historically assigned rider is an idempotent no-op
        Order delivered = sampleOrder(OrderStatus.DELIVERED, "SUCCEEDED", null);
        assertEquals(TransitionOutcome.IDEMPOTENT_NO_OP,
                OrderTransitionPolicy.validateTransition(delivered, OrderStatus.DELIVERED, ASSIGNED_RIDER, false, true));
    }

    @Test
    void rejectsUnpaidOrderAcceptanceWithConflict() {
        for (String unpaidStatus : List.of("PENDING", "FAILED")) {
            Order order = sampleOrder(OrderStatus.PLACED, unpaidStatus, null);
            OrderException ex = assertThrows(OrderException.class, () ->
                    OrderTransitionPolicy.validateTransition(order, OrderStatus.ACCEPTED, OWNER_RESTAURANT, false, false));
            assertEquals(HttpStatus.CONFLICT, ex.getStatus());
            assertEquals("PAYMENT_REQUIRED_FOR_ACCEPTANCE", ex.getCode());
        }
    }

    @Test
    void rejectsDuplicateReadyAndTerminalMutations() {
        Order ready = sampleOrder(OrderStatus.READY, "SUCCEEDED", RIDER_ID);
        OrderException dupReady = assertThrows(OrderException.class, () ->
                OrderTransitionPolicy.validateTransition(ready, OrderStatus.READY, OWNER_RESTAURANT, false, false));
        assertEquals(HttpStatus.CONFLICT, dupReady.getStatus());
        assertEquals("INVALID_ORDER_TRANSITION", dupReady.getCode());

        Order cancelled = sampleOrder(OrderStatus.CANCELLED, "PENDING", null);
        OrderException dupCancel = assertThrows(OrderException.class, () ->
                OrderTransitionPolicy.validateTransition(cancelled, OrderStatus.CANCELLED, OWNER_CUSTOMER, false, false));
        assertEquals(HttpStatus.CONFLICT, dupCancel.getStatus());
        assertEquals("INVALID_ORDER_TRANSITION", dupCancel.getCode());

        Order delivered = sampleOrder(OrderStatus.DELIVERED, "SUCCEEDED", null);
        OrderException deliveredCancel = assertThrows(OrderException.class, () ->
                OrderTransitionPolicy.validateTransition(delivered, OrderStatus.CANCELLED, ADMIN, false, false));
        assertEquals(HttpStatus.CONFLICT, deliveredCancel.getStatus());
        assertEquals("INVALID_ORDER_TRANSITION", deliveredCancel.getCode());
    }

    @Test
    void enforcesCancellationMatrixAcrossAllRolesAndStates() {
        // Customer: PLACED only
        assertEquals(TransitionOutcome.APPLY,
                OrderTransitionPolicy.validateTransition(
                        sampleOrder(OrderStatus.PLACED, "PENDING", null), OrderStatus.CANCELLED, OWNER_CUSTOMER, false, false));
        assertOrderError(HttpStatus.FORBIDDEN, "ACCESS_DENIED", () ->
                OrderTransitionPolicy.validateTransition(
                        sampleOrder(OrderStatus.ACCEPTED, "SUCCEEDED", null), OrderStatus.CANCELLED, OWNER_CUSTOMER, false, false));
        assertOrderError(HttpStatus.FORBIDDEN, "ACCESS_DENIED", () ->
                OrderTransitionPolicy.validateTransition(
                        sampleOrder(OrderStatus.READY, "SUCCEEDED", null), OrderStatus.CANCELLED, OWNER_CUSTOMER, false, false));
        assertOrderError(HttpStatus.CONFLICT, "INVALID_ORDER_TRANSITION", () ->
                OrderTransitionPolicy.validateTransition(
                        sampleOrder(OrderStatus.PICKED_UP, "SUCCEEDED", RIDER_ID), OrderStatus.CANCELLED, OWNER_CUSTOMER, false, false));

        // Restaurant & Admin: PLACED, ACCEPTED, READY; denied at PICKED_UP
        for (Identity actor : List.of(OWNER_RESTAURANT, ADMIN)) {
            for (OrderStatus prePickup : List.of(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY)) {
                assertEquals(TransitionOutcome.APPLY,
                        OrderTransitionPolicy.validateTransition(
                                sampleOrder(prePickup, "SUCCEEDED", null), OrderStatus.CANCELLED, actor, false, false));
            }
            assertOrderError(HttpStatus.CONFLICT, "INVALID_ORDER_TRANSITION", () ->
                    OrderTransitionPolicy.validateTransition(
                            sampleOrder(OrderStatus.PICKED_UP, "SUCCEEDED", RIDER_ID), OrderStatus.CANCELLED, actor, false, false));
        }

        // Rider: never allowed to cancel (403 pre-pickup; 409 at PICKED_UP where cancellation is illegal for all roles)
        for (OrderStatus status : List.of(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY)) {
            assertOrderError(HttpStatus.FORBIDDEN, "ACCESS_DENIED", () ->
                    OrderTransitionPolicy.validateTransition(
                            sampleOrder(status, "SUCCEEDED", RIDER_ID), OrderStatus.CANCELLED, ASSIGNED_RIDER, true, true));
        }
        assertOrderError(HttpStatus.CONFLICT, "INVALID_ORDER_TRANSITION", () ->
                OrderTransitionPolicy.validateTransition(
                        sampleOrder(OrderStatus.PICKED_UP, "SUCCEEDED", RIDER_ID), OrderStatus.CANCELLED, ASSIGNED_RIDER, true, true));
    }

    @Test
    void enforcesOwnershipAndExplicitAdminRestrictions() {
        Order order = sampleOrder(OrderStatus.PLACED, "SUCCEEDED", null);
        assertOrderError(HttpStatus.FORBIDDEN, "ACCESS_DENIED", () ->
                OrderTransitionPolicy.validateTransition(order, OrderStatus.CANCELLED, OTHER_CUSTOMER, false, false));
        assertOrderError(HttpStatus.FORBIDDEN, "ACCESS_DENIED", () ->
                OrderTransitionPolicy.validateTransition(order, OrderStatus.ACCEPTED, OTHER_RESTAURANT, false, false));
        assertOrderError(HttpStatus.FORBIDDEN, "ACCESS_DENIED", () ->
                OrderTransitionPolicy.validateTransition(order, OrderStatus.ACCEPTED, ADMIN, false, false));
        assertOrderError(HttpStatus.FORBIDDEN, "ACCESS_DENIED", () ->
                OrderTransitionPolicy.validateTransition(order, OrderStatus.ACCEPTED, OWNER_CUSTOMER, false, false));

        // Unassigned or historical-only rider cannot pick up or deliver
        Order ready = sampleOrder(OrderStatus.READY, "SUCCEEDED", RIDER_ID);
        assertOrderError(HttpStatus.FORBIDDEN, "ACCESS_DENIED", () ->
                OrderTransitionPolicy.validateTransition(ready, OrderStatus.PICKED_UP, OTHER_RIDER, false, false));
        assertOrderError(HttpStatus.FORBIDDEN, "ACCESS_DENIED", () ->
                OrderTransitionPolicy.validateTransition(ready, OrderStatus.PICKED_UP, ASSIGNED_RIDER, false, true));

        // Read access checks
        OrderTransitionPolicy.validateOrderReadAccess(ready, OWNER_CUSTOMER, false);
        OrderTransitionPolicy.validateOrderReadAccess(ready, OWNER_RESTAURANT, false);
        OrderTransitionPolicy.validateOrderReadAccess(ready, ASSIGNED_RIDER, true);
        OrderTransitionPolicy.validateOrderReadAccess(ready, ADMIN, false);
        assertOrderError(HttpStatus.FORBIDDEN, "ACCESS_DENIED", () ->
                OrderTransitionPolicy.validateOrderReadAccess(ready, OTHER_CUSTOMER, false));
        assertOrderError(HttpStatus.FORBIDDEN, "ACCESS_DENIED", () ->
                OrderTransitionPolicy.validateOrderReadAccess(ready, OTHER_RESTAURANT, false));
        assertOrderError(HttpStatus.FORBIDDEN, "ACCESS_DENIED", () ->
                OrderTransitionPolicy.validateOrderReadAccess(ready, OTHER_RIDER, false));
    }

    @Test
    void calculatesMonetaryTotalWithCheckedArithmetic() {
        long total = OrderService.calculateTotal(List.of(
                new OrderItemRequest("Chicken Biryani", 2, 25000L),
                new OrderItemRequest("Cold Drink", 1, 5000L)));
        assertEquals(55000L, total);

        assertOrderError(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", () -> OrderService.calculateTotal(List.of()));
        assertOrderError(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", () ->
                OrderService.calculateTotal(List.of(new OrderItemRequest("Free Item", 1, 0L))));
        assertOrderError(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", () ->
                OrderService.calculateTotal(List.of(new OrderItemRequest("Bad Qty", 0, 100L))));
        assertOrderError(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", () ->
                OrderService.calculateTotal(List.of(new OrderItemRequest("Neg Qty", -1, 100L))));
        assertOrderError(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", () ->
                OrderService.calculateTotal(List.of(new OrderItemRequest("Neg Price", 1, -100L))));
        assertOrderError(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", () ->
                OrderService.calculateTotal(List.of(new OrderItemRequest("Mul Overflow", 2, Long.MAX_VALUE))));
        assertOrderError(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", () ->
                OrderService.calculateTotal(List.of(
                        new OrderItemRequest("First", 1, Long.MAX_VALUE),
                        new OrderItemRequest("Second", 1, 1L))));
    }

    @Test
    void validatesIdempotencyKeyBoundaries() {
        assertEquals("order-om-001", IdempotencyService.validateKey("  order-om-001  "));
        assertEquals(255, IdempotencyService.validateKey("k".repeat(255)).length());

        assertOrderError(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", () -> IdempotencyService.validateKey(null));
        assertOrderError(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", () -> IdempotencyService.validateKey("   "));
        assertOrderError(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", () -> IdempotencyService.validateKey("k".repeat(256)));
        assertOrderError(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", () -> IdempotencyService.validateKey("bad\nkey"));
    }

    @Test
    void computesStableOrderSensitiveCollisionSafeFingerprints() {
        DeliveryLocation locA = new DeliveryLocation(22.5726, 88.3639);
        CreateOrderRequest req1 = new CreateOrderRequest(
                RESTAURANT_ID,
                List.of(new OrderItemRequest("Chicken Biryani", 2, 25000L), new OrderItemRequest("Cold Drink", 1, 5000L)),
                locA);
        CreateOrderRequest req1Equivalent = new CreateOrderRequest(
                RESTAURANT_ID,
                List.of(new OrderItemRequest("  Chicken Biryani  ", 2, 25000L), new OrderItemRequest("Cold Drink", 1, 5000L)),
                new DeliveryLocation(22.572600, 88.363900));

        String fp1 = IdempotencyService.computeFingerprint(req1);
        assertEquals(64, fp1.length());
        assertEquals(fp1, IdempotencyService.computeFingerprint(req1Equivalent));

        // Zero sign normalization
        CreateOrderRequest zeroPos = new CreateOrderRequest(
                RESTAURANT_ID, List.of(new OrderItemRequest("Item", 1, 100L)), new DeliveryLocation(0.0, 0.0));
        CreateOrderRequest zeroNeg = new CreateOrderRequest(
                RESTAURANT_ID, List.of(new OrderItemRequest("Item", 1, 100L)), new DeliveryLocation(-0.0, -0.0));
        assertEquals(IdempotencyService.computeFingerprint(zeroPos), IdempotencyService.computeFingerprint(zeroNeg));

        // Changed quantity, price, name, restaurant, coordinates, and item order must differ
        CreateOrderRequest changedQty = new CreateOrderRequest(
                RESTAURANT_ID,
                List.of(new OrderItemRequest("Chicken Biryani", 3, 25000L), new OrderItemRequest("Cold Drink", 1, 5000L)),
                locA);
        CreateOrderRequest reordered = new CreateOrderRequest(
                RESTAURANT_ID,
                List.of(new OrderItemRequest("Cold Drink", 1, 5000L), new OrderItemRequest("Chicken Biryani", 2, 25000L)),
                locA);
        CreateOrderRequest changedRestaurant = new CreateOrderRequest(
                OTHER_RESTAURANT_ID, req1.items(), locA);
        CreateOrderRequest changedLoc = new CreateOrderRequest(
                RESTAURANT_ID, req1.items(), new DeliveryLocation(22.5727, 88.3639));

        assertNotEquals(fp1, IdempotencyService.computeFingerprint(changedQty));
        assertNotEquals(fp1, IdempotencyService.computeFingerprint(reordered));
        assertNotEquals(fp1, IdempotencyService.computeFingerprint(changedRestaurant));
        assertNotEquals(fp1, IdempotencyService.computeFingerprint(changedLoc));

        // Delimiter collision resistance
        CreateOrderRequest delimA = new CreateOrderRequest(
                RESTAURANT_ID, List.of(new OrderItemRequest("a:1", 2, 300L)), locA);
        CreateOrderRequest delimB = new CreateOrderRequest(
                RESTAURANT_ID, List.of(new OrderItemRequest("a", 12, 300L)), locA);
        assertNotEquals(IdempotencyService.computeFingerprint(delimA), IdempotencyService.computeFingerprint(delimB));
    }

    private static void assertOrderError(HttpStatus expectedStatus, String expectedCode, Runnable action) {
        OrderException ex = assertThrows(OrderException.class, action::run);
        assertEquals(expectedStatus, ex.getStatus());
        assertEquals(expectedCode, ex.getCode());
    }
}
