package tech.omslabs.tomatolive.dispatch;

import org.springframework.http.HttpStatus;

/**
 * Authoritative Phase 08 error factory for dispatch and delivery offer operations.
 */
public final class DispatchErrors {

    private DispatchErrors() {
    }

    public static DispatchException accessDenied() {
        return new DispatchException(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Access to this resource is denied.");
    }

    public static DispatchException offerNotFound() {
        return new DispatchException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Delivery offer not found.");
    }

    public static DispatchException offerExpired() {
        return new DispatchException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "The delivery offer is expired or no longer available.");
    }

    public static DispatchException orderAlreadyAssigned() {
        return new DispatchException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED", "Order already has an active rider assignment.");
    }

    public static DispatchException riderCapacityExceeded() {
        return new DispatchException(HttpStatus.CONFLICT, "RIDER_CAPACITY_EXCEEDED", "Rider has no available delivery capacity.");
    }

    public static DispatchException riderOffline() {
        return new DispatchException(HttpStatus.CONFLICT, "RIDER_OFFLINE", "Rider location is stale or offline.");
    }

    public static DispatchException orderNotReady() {
        return new DispatchException(HttpStatus.CONFLICT, "INVALID_ORDER_TRANSITION", "Order is not eligible for assignment.");
    }

    public static DispatchException staleClaim() {
        return new DispatchException(HttpStatus.CONFLICT, "STALE_DISPATCH_CLAIM", "Dispatch job claim ownership was lost.");
    }
}
