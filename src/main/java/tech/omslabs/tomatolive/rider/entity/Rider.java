package tech.omslabs.tomatolive.rider.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import tech.omslabs.tomatolive.auth.enums.Role;

@Entity
@Table(name = "riders")
public class Rider {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, unique = true, updatable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, updatable = false)
    private Role role;

    @Column(name = "capacity", nullable = false)
    private int capacity;

    // Owned exclusively by PostgreSQL V5 assignment_load trigger (ADR-015). Never mutate in Java.
    @Column(name = "active_orders", nullable = false, insertable = false, updatable = false)
    private int activeOrders;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false, insertable = false, updatable = false)
    private Instant updatedAt;

    protected Rider() {
    }

    public Rider(UUID id, UUID userId, int capacity, boolean enabled) {
        this.id = id;
        this.userId = userId;
        this.role = Role.RIDER;
        this.capacity = capacity;
        this.enabled = enabled;
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public Role getRole() {
        return role;
    }

    public int getCapacity() {
        return capacity;
    }

    public int getActiveOrders() {
        return activeOrders;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
