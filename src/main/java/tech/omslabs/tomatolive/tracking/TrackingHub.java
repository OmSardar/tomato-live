package tech.omslabs.tomatolive.tracking;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tech.omslabs.tomatolive.tracking.TrackingReader.TrackedOrder;
import tech.omslabs.tomatolive.tracking.TrackingReader.TrackingSnapshot;

/**
 * Thread-safe SSE subscriber registry, change detector, keepalive manager, and bounded delivery hub.
 *
 * Semantics:
 *   - Current-state streaming (not durable event replay of every historical intermediate transition).
 *   - Bounded connections & virtual-thread delivery with per-subscriber single-flight send guard
 *     so slow clients never block unrelated subscribers or dispatch workers.
 *   - Zero DB/Redis calls when no subscribers are connected.
 *   - Skipped refreshes coalesce to the newest available snapshot.
 */
@Component
public class TrackingHub implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(TrackingHub.class);

    private record PendingWrite(String eventName, TrackingSnapshot snapshot, boolean keepAlive, boolean closeAfter) {
    }

    static final class Subscriber {
        final UUID orderId;
        final UUID customerId;
        final Instant jwtExpiresAt;
        final Instant streamDeadline;
        final SseEmitter emitter;
        final AtomicBoolean closed = new AtomicBoolean(false);
        final AtomicBoolean writing = new AtomicBoolean(false);
        final AtomicReference<PendingWrite> pending = new AtomicReference<>();
        volatile TrackingSnapshot lastDelivered;
        volatile Instant lastSentAt;

        Subscriber(UUID orderId, UUID customerId, Instant jwtExpiresAt, Instant streamDeadline, SseEmitter emitter, Instant now) {
            this.orderId = orderId;
            this.customerId = customerId;
            this.jwtExpiresAt = jwtExpiresAt;
            this.streamDeadline = streamDeadline;
            this.emitter = emitter;
            this.lastSentAt = now;
        }
    }

    private final TrackingReader trackingReader;
    private final Clock clock;
    private final Duration maxStreamLifetime;
    private final Duration heartbeatInterval;
    private final int maxConnections;
    private final int maxConnectionsPerCustomer;
    private final AtomicInteger activeCount = new AtomicInteger(0);
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private final ConcurrentHashMap<UUID, Set<Subscriber>> subscribersByOrder = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Integer> activeByCustomer = new ConcurrentHashMap<>();
    private final ExecutorService deliveryExecutor = Executors.newVirtualThreadPerTaskExecutor();

    @org.springframework.beans.factory.annotation.Autowired
    public TrackingHub(
            TrackingReader trackingReader,
            Clock clock,
            @Value("${tomato.tracking.max-lifetime:15m}") Duration maxStreamLifetime,
            @Value("${tomato.tracking.heartbeat-interval:15s}") Duration heartbeatInterval,
            @Value("${tomato.tracking.max-connections:500}") int maxConnections,
            @Value("${tomato.tracking.max-connections-per-customer:25}") int maxConnectionsPerCustomer) {
        if (maxStreamLifetime == null || maxStreamLifetime.isZero() || maxStreamLifetime.isNegative()) {
            throw new IllegalStateException("max-lifetime must be positive.");
        }
        if (heartbeatInterval == null || heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
            throw new IllegalStateException("heartbeat-interval must be positive.");
        }
        if (maxConnections <= 0) {
            throw new IllegalStateException("max-connections must be positive.");
        }
        if (maxConnectionsPerCustomer <= 0) {
            throw new IllegalStateException("max-connections-per-customer must be positive.");
        }
        this.trackingReader = trackingReader;
        this.clock = clock;
        this.maxStreamLifetime = maxStreamLifetime;
        this.heartbeatInterval = heartbeatInterval;
        this.maxConnections = maxConnections;
        this.maxConnectionsPerCustomer = maxConnectionsPerCustomer;
    }

    public SseEmitter subscribe(UUID orderId, UUID customerId, Instant jwtExpiresAt, TrackingSnapshot initialSnapshot) {
        Instant now = clock.instant();
        if (jwtExpiresAt == null || !jwtExpiresAt.isAfter(now)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication token expired.");
        }

        // Terminal orders send one snapshot and close immediately without retaining any subscriber.
        if (initialSnapshot.isTerminal()) {
            SseEmitter terminalEmitter = new SseEmitter(5_000L);
            try {
                terminalEmitter.send(SseEmitter.event()
                        .name("snapshot")
                        .data(initialSnapshot, MediaType.APPLICATION_JSON));
                terminalEmitter.complete();
            } catch (IOException ex) {
                terminalEmitter.completeWithError(ex);
            }
            return terminalEmitter;
        }

        boolean[] customerSlotAcquired = {false};
        activeByCustomer.compute(customerId, (key, count) -> {
            int current = count == null ? 0 : count;
            if (current >= maxConnectionsPerCustomer) {
                return count;
            }
            customerSlotAcquired[0] = true;
            return current + 1;
        });
        if (!customerSlotAcquired[0]) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many concurrent tracking streams.");
        }

        if (activeCount.incrementAndGet() > maxConnections) {
            activeCount.decrementAndGet();
            releaseCustomerSlot(customerId);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Tracking stream capacity reached.");
        }

        Instant maxDeadline = now.plus(maxStreamLifetime);
        Instant effectiveDeadline = jwtExpiresAt.isBefore(maxDeadline) ? jwtExpiresAt : maxDeadline;
        long timeoutMs = Math.max(1_000L, Duration.between(now, effectiveDeadline).toMillis());
        SseEmitter emitter = new SseEmitter(timeoutMs);
        Subscriber sub = new Subscriber(orderId, customerId, jwtExpiresAt, effectiveDeadline, emitter, now);

        emitter.onCompletion(() -> removeSubscriber(sub));
        emitter.onTimeout(() -> closeSubscriber(sub));
        emitter.onError(ex -> closeSubscriber(sub));

        try {
            emitter.send(SseEmitter.event()
                    .name("snapshot")
                    .data(initialSnapshot, MediaType.APPLICATION_JSON));
            sub.lastDelivered = initialSnapshot;
            sub.lastSentAt = clock.instant();
        } catch (IOException | RuntimeException ex) {
            removeSubscriber(sub);
            emitter.completeWithError(ex);
            return emitter;
        }

        subscribersByOrder.computeIfAbsent(orderId, ignored -> ConcurrentHashMap.newKeySet()).add(sub);
        return emitter;
    }

    @Scheduled(
            fixedDelayString = "${tomato.tracking.refresh-ms:1000}",
            initialDelayString = "${tomato.tracking.refresh-ms:1000}")
    public void refresh() {
        if (subscribersByOrder.isEmpty() || !refreshing.compareAndSet(false, true)) {
            return;
        }
        try {
            Instant now = clock.instant();
            List<UUID> activeOrderIds = new ArrayList<>();
            for (Map.Entry<UUID, Set<Subscriber>> entry : subscribersByOrder.entrySet()) {
                for (Subscriber sub : entry.getValue()) {
                    if (!now.isBefore(sub.jwtExpiresAt) || !now.isBefore(sub.streamDeadline)) {
                        closeSubscriber(sub);
                    }
                }
                if (!entry.getValue().isEmpty()) {
                    activeOrderIds.add(entry.getKey());
                } else {
                    subscribersByOrder.remove(entry.getKey(), entry.getValue());
                }
            }
            if (activeOrderIds.isEmpty()) {
                return;
            }

            final Map<UUID, TrackedOrder> batch;
            try {
                batch = trackingReader.loadBatch(activeOrderIds);
            } catch (RuntimeException ex) {
                // Do NOT misreport Redis/DB outages as rider offline; close active streams so clients reconnect cleanly.
                log.warn("Tracking refresh failed ({}); closing affected streams for clean reconnect",
                        ex.getClass().getSimpleName());
                for (UUID oid : activeOrderIds) {
                    Set<Subscriber> subs = subscribersByOrder.get(oid);
                    if (subs != null) {
                        subs.forEach(this::closeSubscriber);
                    }
                }
                return;
            }

            for (UUID orderId : activeOrderIds) {
                Set<Subscriber> subs = subscribersByOrder.get(orderId);
                if (subs == null || subs.isEmpty()) {
                    continue;
                }
                TrackedOrder tracked = batch.get(orderId);
                if (tracked == null) {
                    subs.forEach(this::closeSubscriber);
                    continue;
                }
                TrackingSnapshot next = tracked.snapshot();
                for (Subscriber sub : subs) {
                    if (!tracked.customerId().equals(sub.customerId)
                            || !now.isBefore(sub.jwtExpiresAt)
                            || !now.isBefore(sub.streamDeadline)) {
                        closeSubscriber(sub);
                        continue;
                    }
                    String eventName = detectEvent(sub.lastDelivered, next);
                    if (eventName != null) {
                        enqueueWrite(sub, new PendingWrite(eventName, next, false, next.isTerminal()));
                    } else if (Duration.between(sub.lastSentAt, now).compareTo(heartbeatInterval) >= 0) {
                        enqueueWrite(sub, new PendingWrite(null, null, true, false));
                    }
                }
            }
        } finally {
            refreshing.set(false);
        }
    }

    public static String detectEvent(TrackingSnapshot prev, TrackingSnapshot next) {
        if (prev == null) {
            return "snapshot";
        }
        if (!Objects.equals(prev.status(), next.status())) {
            return "status";
        }
        if (!Objects.equals(prev.riderId(), next.riderId())) {
            return "assignment";
        }
        if (!Objects.equals(prev.riderOnline(), next.riderOnline())
                || !Objects.equals(prev.location(), next.location())
                || !Objects.equals(prev.etaSeconds(), next.etaSeconds())) {
            return "location";
        }
        return null;
    }

    public int activeSubscribers() {
        return activeCount.get();
    }

    private void enqueueWrite(Subscriber sub, PendingWrite write) {
        if (sub.closed.get()) {
            return;
        }
        // Coalesce to newest pending snapshot instead of queueing an unbounded backlog.
        sub.pending.set(write);
        if (sub.writing.compareAndSet(false, true)) {
            deliveryExecutor.execute(() -> drainWrites(sub));
        }
    }

    private void drainWrites(Subscriber sub) {
        try {
            while (!sub.closed.get()) {
                PendingWrite write = sub.pending.getAndSet(null);
                if (write == null) {
                    break;
                }
                if (write.keepAlive()) {
                    sub.emitter.send(SseEmitter.event().comment("keep-alive"));
                    sub.lastSentAt = clock.instant();
                } else {
                    sub.emitter.send(SseEmitter.event()
                            .name(write.eventName())
                            .data(write.snapshot(), MediaType.APPLICATION_JSON));
                    sub.lastDelivered = write.snapshot();
                    sub.lastSentAt = clock.instant();
                    if (write.closeAfter()) {
                        closeSubscriber(sub);
                        return;
                    }
                }
            }
        } catch (IOException | RuntimeException ex) {
            closeSubscriber(sub);
        } finally {
            sub.writing.set(false);
            if (!sub.closed.get() && sub.pending.get() != null && sub.writing.compareAndSet(false, true)) {
                deliveryExecutor.execute(() -> drainWrites(sub));
            }
        }
    }

    private void closeSubscriber(Subscriber sub) {
        removeSubscriber(sub);
        try {
            sub.emitter.complete();
        } catch (RuntimeException ignored) {
            // Already completed or disconnected.
        }
    }

    private void removeSubscriber(Subscriber sub) {
        if (!sub.closed.compareAndSet(false, true)) {
            return;
        }
        activeCount.decrementAndGet();
        releaseCustomerSlot(sub.customerId);
        subscribersByOrder.computeIfPresent(sub.orderId, (key, set) -> {
            set.remove(sub);
            return set.isEmpty() ? null : set;
        });
    }

    private void releaseCustomerSlot(UUID customerId) {
        activeByCustomer.computeIfPresent(customerId, (key, count) -> count <= 1 ? null : count - 1);
    }

    @Override
    public void destroy() {
        for (Set<Subscriber> subs : subscribersByOrder.values()) {
            for (Subscriber sub : subs) {
                closeSubscriber(sub);
            }
        }
        subscribersByOrder.clear();
        activeByCustomer.clear();
        deliveryExecutor.shutdown();
        try {
            if (!deliveryExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                deliveryExecutor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            deliveryExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
