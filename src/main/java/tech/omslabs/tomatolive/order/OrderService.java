package tech.omslabs.tomatolive.order;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;
import tech.omslabs.tomatolive.order.CreateOrderRequest.OrderItemRequest;
import tech.omslabs.tomatolive.order.IdempotencyService.ClaimResult;
import tech.omslabs.tomatolive.order.IdempotencyService.Replay;
import tech.omslabs.tomatolive.order.OrderTransitionPolicy.TransitionOutcome;

/**
 * Transactional order lifecycle service.
 * Global lock order (ADR-005): orders -> delivery_offers -> riders -> delivery_assignments -> dispatch_jobs.
 */
@Service
public class OrderService {

    private static final String INITIAL_PAYMENT_STATUS = "PENDING";
    private static final int CREATED_STATUS = HttpStatus.CREATED.value();

    public record CreationResult(OrderResponse response, int httpStatus) {
    }

    private final OrderRepository orderRepository;
    private final IdempotencyService idempotencyService;

    public OrderService(OrderRepository orderRepository, IdempotencyService idempotencyService) {
        this.orderRepository = orderRepository;
        this.idempotencyService = idempotencyService;
    }

    /**
     * Computes authoritative backend order total in integer minor units (paise) using checked arithmetic.
     * Note: accepting request unit_price is a mock-ordering competition assumption, not production catalogue pricing.
     */
    public static long calculateTotal(List<OrderItemRequest> items) {
        if (items == null || items.isEmpty()) {
            throw OrderErrors.validationError("Order must contain at least one item.");
        }
        long total = 0L;
        for (OrderItemRequest item : items) {
            if (item == null || item.name() == null || item.name().isBlank()) {
                throw OrderErrors.validationError("Order item name must not be blank.");
            }
            if (item.quantity() == null || item.quantity() <= 0) {
                throw OrderErrors.validationError("Order item quantity must be positive.");
            }
            if (item.unitPrice() == null || item.unitPrice() < 0) {
                throw OrderErrors.validationError("Order item unit_price must not be negative.");
            }
            try {
                long itemTotal = Math.multiplyExact(item.unitPrice(), item.quantity().longValue());
                total = Math.addExact(total, itemTotal);
            } catch (ArithmeticException ex) {
                throw OrderErrors.validationError("Order total exceeds supported numeric bounds.");
            }
        }
        if (total <= 0L) {
            throw OrderErrors.validationError("Order total must be greater than zero.");
        }
        return total;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CreationResult createOrder(Identity identity, String rawIdempotencyKey, CreateOrderRequest request) {
        if (identity == null || identity.role() != Role.CUSTOMER || !orderRepository.isActorEnabled(identity)) {
            throw OrderErrors.accessDenied();
        }
        String idempotencyKey = IdempotencyService.validateKey(rawIdempotencyKey);
        long total = calculateTotal(request.items());
        String requestHash = IdempotencyService.computeFingerprint(request);
        UUID proposedOrderId = UUID.randomUUID();

        ClaimResult claim = idempotencyService.claimOrReplay(
                identity.actorId(), idempotencyKey, requestHash, proposedOrderId);
        if (claim instanceof Replay replay) {
            return new CreationResult(replay.response(), replay.status());
        }

        Boolean restaurantEnabled = orderRepository.findRestaurantEnabled(request.restaurantId())
                .orElseThrow(OrderErrors::restaurantNotFound);
        if (!restaurantEnabled) {
            throw OrderErrors.invalidTransition("Restaurant is currently unavailable.");
        }

        orderRepository.insertOrder(
                proposedOrderId,
                identity.actorId(),
                request.restaurantId(),
                total,
                request.deliveryLocation().lat(),
                request.deliveryLocation().lng());
        orderRepository.insertOrderItems(proposedOrderId, request.items());
        orderRepository.insertInitialPayment(proposedOrderId, total);
        orderRepository.insertStatusHistory(
                proposedOrderId, null, OrderStatus.PLACED, identity.userId(), "ORDER_CREATED");

        OrderResponse response = new OrderResponse(
                proposedOrderId, OrderStatus.PLACED, total, INITIAL_PAYMENT_STATUS, null);
        idempotencyService.storeResponse(identity.actorId(), idempotencyKey, CREATED_STATUS, response);
        return new CreationResult(response, CREATED_STATUS);
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(Identity identity, UUID orderId) {
        if (!orderRepository.isActorEnabled(identity)) {
            throw OrderErrors.accessDenied();
        }
        Order order = orderRepository.findOrderById(orderId)
                .orElseThrow(OrderErrors::orderNotFound);
        boolean isAssignedRider = identity != null
                && identity.role() == Role.RIDER
                && orderRepository.hasHistoricalOrActiveAssignment(orderId, identity.actorId());
        OrderTransitionPolicy.validateOrderReadAccess(order, identity, isAssignedRider);
        return order.toResponse();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public OrderResponse updateStatus(Identity identity, UUID orderId, OrderStatus targetStatus) {
        if (!orderRepository.isActorEnabled(identity)) {
            throw OrderErrors.accessDenied();
        }
        if (!orderRepository.lockOrderForUpdate(orderId)) {
            throw OrderErrors.orderNotFound();
        }
        Order order = orderRepository.findOrderById(orderId)
                .orElseThrow(OrderErrors::orderNotFound);

        boolean hasActiveAssignment = identity != null
                && identity.role() == Role.RIDER
                && identity.actorId().equals(order.activeRiderId());
        boolean hasHistoricalAssignment = identity != null
                && identity.role() == Role.RIDER
                && (hasActiveAssignment || orderRepository.hasHistoricalOrActiveAssignment(orderId, identity.actorId()));

        TransitionOutcome outcome = OrderTransitionPolicy.validateTransition(
                order, targetStatus, identity, hasActiveAssignment, hasHistoricalAssignment);
        if (outcome == TransitionOutcome.IDEMPOTENT_NO_OP) {
            return order.toResponse();
        }

        if (targetStatus == OrderStatus.CANCELLED) {
            // Global lock order: orders (already held) -> dispatch_jobs -> delivery_offers -> riders -> delivery_assignments.
            orderRepository.cancelLiveDispatchJobs(orderId);
            orderRepository.cancelPendingOffers(orderId);
            orderRepository.lockActiveAssignmentRiderForUpdate(orderId);
            orderRepository.closeActiveAssignment(orderId, "CANCELLED");
        } else if (targetStatus == OrderStatus.DELIVERED) {
            orderRepository.lockActiveAssignmentRiderForUpdate(orderId);
            orderRepository.closeActiveAssignment(orderId, "DELIVERED");
        }

        orderRepository.updateOrderStatus(orderId, targetStatus);

        if (targetStatus == OrderStatus.READY) {
            orderRepository.insertDispatchJob(orderId);
        }

        orderRepository.insertStatusHistory(
                orderId, order.status(), targetStatus, identity.userId(), "STATUS_UPDATED");

        return orderRepository.findOrderById(orderId)
                .orElseThrow(OrderErrors::orderNotFound)
                .toResponse();
    }
}
