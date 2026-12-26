package tech.omslabs.tomatolive.auth.repository;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import tech.omslabs.tomatolive.auth.entity.User;

public interface UserRepository extends JpaRepository<User, UUID> {

    Optional<User> findByIdAndEnabledTrue(UUID id);
}
