package tech.omslabs.tomatolive.order;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;

public final class OrderTransitionPolicy {

    public enum TransitionOutcome {
        APPLY,
        IDEMPOTENT_NO_OP
    }

    private static final String PAYMENT_SUCCEEDED = "SUCCEEDED";
    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS = createTransitionMatrix();

    private OrderTransitionPolicy() {
    }

    private static Map<OrderStatus, Set<OrderStatus>> createTransitionMatrix() {
        EnumMap<OrderStatus, Set<OrderStatus>> map = new EnumMap<>(OrderStatus.class);
        map.put(OrderStatus.PLACED, EnumSet.of(OrderStatus.ACCEPTED, OrderStatus.CANCELLED));
        map.put(OrderStatus.ACCEPTED, EnumSet.of(OrderStatus.READY, OrderStatus.CANCELLED));
        map.put(OrderStatus.READY, EnumSet.of(OrderStatus.PICKED_UP, OrderStatus.CANCELLED));
        map.put(OrderStatus.PICKED_UP, EnumSet.of(OrderStatus.DELIVERED));
        map.put(OrderStatus.DELIVERED, EnumSet.noneOf(OrderStatus.class));
        map.put(OrderStatus.CANCELLED, EnumSet.noneOf(OrderStatus.class));
        return Map.copyOf(map);
    }

    public static boolean isLegalTransition(OrderStatus from, OrderStatus to) {
        if (from == null || to == null) {
            return false;
        }
        return ALLOWED_TRANSITIONS.getOrDefault(from, Set.of()).contains(to);
    }

    public static void validateOrderReadAccess(Order order, Identity identity, boolean isAssignedRider) {
        if (order == null || identity == null) {
            throw OrderErrors.accessDenied();
        }
        boolean allowed = switch (identity.role()) {
            case CUSTOMER -> order.customerId().equals(identity.actorId());
            case RESTAURANT -> order.restaurantId().equals(identity.actorId());
            case RIDER -> isAssignedRider;
            case ADMIN -> true;
        };
        if (!allowed) {
            throw OrderErrors.accessDenied();
        }
    }

    public static TransitionOutcome validateTransition(
            Order order,
            OrderStatus target,
            Identity identity,
            boolean hasActiveAssignment,
            boolean hasHistoricalAssignment) {
        if (order == null || target == null || identity == null) {
            throw OrderErrors.validationError("Invalid order status transition request.");
        }

        OrderStatus current = order.status();

        // 1. Verify resource ownership first so callers cannot probe another actor's order state.
        boolean isOwnerOrAuthorizedActor = switch (identity.role()) {
            case CUSTOMER -> order.customerId().equals(identity.actorId());
            case RESTAURANT -> order.restaurantId().equals(identity.actorId());
            case RIDER -> hasActiveAssignment
                    || (current == OrderStatus.DELIVERED && target == OrderStatus.DELIVERED && hasHistoricalAssignment);
            case ADMIN -> true;
        };
        if (!isOwnerOrAuthorizedActor) {
            throw OrderErrors.accessDenied();
        }

        // 2. Repeated DELIVERED by the same historically assigned rider is an idempotent no-op (Phase 08 & INV-08).
        if (current == OrderStatus.DELIVERED
                && target == OrderStatus.DELIVERED
                && identity.role() == Role.RIDER
                && hasHistoricalAssignment) {
            return TransitionOutcome.IDEMPOTENT_NO_OP;
        }

        // 3. Enforce legal state machine transitions (rejects skipped, reversed, terminal, and duplicate READY).
        if (!isLegalTransition(current, target)) {
            throw OrderErrors.invalidTransition("The requested order status transition is not allowed.");
        }

        // 4. Enforce actor role permissions for the legal transition.
        if (!isRolePermitted(current, target, identity.role(), hasActiveAssignment)) {
            throw OrderErrors.accessDenied();
        }

        // 5. Enforce payment prerequisite before restaurant acceptance.
        if (current == OrderStatus.PLACED
                && target == OrderStatus.ACCEPTED
                && !PAYMENT_SUCCEEDED.equals(order.paymentStatus())) {
            throw OrderErrors.paymentRequired();
        }

        return TransitionOutcome.APPLY;
    }

    private static boolean isRolePermitted(
            OrderStatus current,
            OrderStatus target,
            Role role,
            boolean hasActiveAssignment) {
        return switch (target) {
            case ACCEPTED, READY -> role == Role.RESTAURANT;
            case PICKED_UP, DELIVERED -> role == Role.RIDER && hasActiveAssignment;
            case CANCELLED -> switch (role) {
                case CUSTOMER -> current == OrderStatus.PLACED;
                case RESTAURANT, ADMIN -> current == OrderStatus.PLACED
                        || current == OrderStatus.ACCEPTED
                        || current == OrderStatus.READY;
                case RIDER -> false;
            };
            case PLACED -> false;
        };
    }
}
