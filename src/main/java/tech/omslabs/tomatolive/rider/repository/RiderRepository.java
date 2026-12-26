package tech.omslabs.tomatolive.rider.repository;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import tech.omslabs.tomatolive.rider.entity.Rider;

public interface RiderRepository extends JpaRepository<Rider, UUID> {

    Optional<Rider> findByUserId(UUID userId);

    Optional<Rider> findByIdAndEnabledTrue(UUID id);
}
