package tech.omslabs.tomatolive.restaurant.repository;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import tech.omslabs.tomatolive.restaurant.entity.Restaurant;

public interface RestaurantRepository extends JpaRepository<Restaurant, UUID> {

    Optional<Restaurant> findByUserId(UUID userId);

    Optional<Restaurant> findByIdAndEnabledTrue(UUID id);
}
