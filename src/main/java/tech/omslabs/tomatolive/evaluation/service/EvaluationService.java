package tech.omslabs.tomatolive.evaluation.service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tech.omslabs.tomatolive.auth.entity.User;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.repository.UserRepository;
import tech.omslabs.tomatolive.auth.service.JwtService;
import tech.omslabs.tomatolive.customer.entity.Customer;
import tech.omslabs.tomatolive.customer.repository.CustomerRepository;
import tech.omslabs.tomatolive.evaluation.dto.CreateActorsRequest;
import tech.omslabs.tomatolive.evaluation.dto.CreateActorsResponse;
import tech.omslabs.tomatolive.evaluation.dto.CreateActorsResponse.Actor;
import tech.omslabs.tomatolive.evaluation.dto.CreateActorsResponse.RiderActor;
import tech.omslabs.tomatolive.evaluation.service.CoordinateGenerator.Point;
import tech.omslabs.tomatolive.restaurant.entity.Restaurant;
import tech.omslabs.tomatolive.restaurant.repository.RestaurantRepository;
import tech.omslabs.tomatolive.rider.entity.Rider;
import tech.omslabs.tomatolive.rider.location.LocationRequest;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore;
import tech.omslabs.tomatolive.rider.repository.RiderRepository;

@Service
@ConditionalOnProperty(name = "tomato.evaluation.enabled", havingValue = "true")
public class EvaluationService {

    private static final Logger log = LoggerFactory.getLogger(EvaluationService.class);

    private final UserRepository userRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final JwtService jwtService;
    private final StringRedisTemplate redisTemplate;
    private final RiderLocationStore riderLocationStore;
    private final TransactionTemplate transactionTemplate;

    public EvaluationService(
            UserRepository userRepository,
            CustomerRepository customerRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            JwtService jwtService,
            StringRedisTemplate redisTemplate,
            RiderLocationStore riderLocationStore,
            TransactionTemplate transactionTemplate) {
        this.userRepository = userRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.jwtService = jwtService;
        this.redisTemplate = redisTemplate;
        this.riderLocationStore = riderLocationStore;
        this.transactionTemplate = transactionTemplate;
    }

    private record SeededRider(UUID id, Point point) {
    }

    private record PersistedBatch(CreateActorsResponse response, List<SeededRider> ridersToSeed) {
    }

    public CreateActorsResponse createActors(CreateActorsRequest request) {
        // Phase 1: Authoritative PostgreSQL commit in one transaction (never issues ADMIN identities).
        PersistedBatch batch = transactionTemplate.execute(status -> persistActors(request));
        if (batch == null) {
            throw new IllegalStateException("Evaluation actor transaction returned null");
        }

        // Phase 2: Post-commit Redis GEO + freshness initialization (not distributed-atomic with PG).
        // Skip Redis completely for zero-rider requests.
        if (!batch.ridersToSeed().isEmpty()) {
            seedRidersInRedis(batch.ridersToSeed());
        }

        log.info("Provisioned eval actors: riders={} restaurants={} customers={}",
                batch.response().riders().size(),
                batch.response().restaurants().size(),
                batch.response().customers().size());
        return batch.response();
    }

    private PersistedBatch persistActors(CreateActorsRequest request) {
        double baseLat = request.near().lat();
        double baseLng = request.near().lng();
        int riderCapacity = request.riderCapacity();

        List<User> users = new ArrayList<>(request.riders() + request.restaurants() + request.customers());
        List<Rider> riderEntities = new ArrayList<>(request.riders());
        List<Restaurant> restaurantEntities = new ArrayList<>(request.restaurants());
        List<Customer> customerEntities = new ArrayList<>(request.customers());

        List<RiderActor> riderDtos = new ArrayList<>(request.riders());
        List<Actor> restaurantDtos = new ArrayList<>(request.restaurants());
        List<Actor> customerDtos = new ArrayList<>(request.customers());
        List<SeededRider> ridersToSeed = new ArrayList<>(request.riders());

        for (int i = 0; i < request.riders(); i++) {
            UUID userId = UUID.randomUUID();
            UUID riderId = UUID.randomUUID();
            Point point = CoordinateGenerator.randomNear(baseLat, baseLng);
            users.add(new User(userId, "Eval Rider " + (i + 1), Role.RIDER, true));
            riderEntities.add(new Rider(riderId, userId, riderCapacity, true));
            ridersToSeed.add(new SeededRider(riderId, point));
            riderDtos.add(new RiderActor(riderId, jwtService.issueToken(userId, riderId, Role.RIDER), riderCapacity));
        }

        for (int i = 0; i < request.restaurants(); i++) {
            UUID userId = UUID.randomUUID();
            UUID restaurantId = UUID.randomUUID();
            String restaurantName = "Eval Restaurant " + (i + 1);
            Point point = CoordinateGenerator.randomNear(baseLat, baseLng);
            users.add(new User(userId, restaurantName, Role.RESTAURANT, true));
            restaurantEntities.add(new Restaurant(restaurantId, userId, restaurantName, point.lat(), point.lng(), true));
            restaurantDtos.add(new Actor(restaurantId, jwtService.issueToken(userId, restaurantId, Role.RESTAURANT)));
        }

        for (int i = 0; i < request.customers(); i++) {
            UUID userId = UUID.randomUUID();
            UUID customerId = UUID.randomUUID();
            users.add(new User(userId, "Eval Customer " + (i + 1), Role.CUSTOMER, true));
            customerEntities.add(new Customer(customerId, userId));
            customerDtos.add(new Actor(customerId, jwtService.issueToken(userId, customerId, Role.CUSTOMER)));
        }

        // Persist parent users first and flush so composite FK (user_id, role) is satisfied.
        userRepository.saveAllAndFlush(users);
        if (!riderEntities.isEmpty()) {
            riderRepository.saveAllAndFlush(riderEntities);
        }
        if (!restaurantEntities.isEmpty()) {
            restaurantRepository.saveAllAndFlush(restaurantEntities);
        }
        if (!customerEntities.isEmpty()) {
            customerRepository.saveAllAndFlush(customerEntities);
        }

        return new PersistedBatch(new CreateActorsResponse(riderDtos, restaurantDtos, customerDtos), ridersToSeed);
    }

    private void seedRidersInRedis(List<SeededRider> ridersToSeed) {
        List<String> seededIds = new ArrayList<>(ridersToSeed.size());
        try {
            // Reuses RiderLocationStore so keys, coord order (lng, lat), and Redis server TIME match Phase 14.
            // Evaluation always mints brand-new UUIDs, so no existing rider position can be overwritten.
            for (SeededRider rider : ridersToSeed) {
                riderLocationStore.update(rider.id(), new LocationRequest(rider.point().lat(), rider.point().lng()));
                seededIds.add(rider.id().toString());
            }
        } catch (RuntimeException ex) {
            log.warn("Redis rider seeding failed after PG commit; cleaning up {} partial entries ({})",
                    seededIds.size(), ex.getClass().getSimpleName());
            compensateRedis(seededIds);
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Rider location initialization failed; retry or send fresh location pings.");
        }
    }

    private void compensateRedis(List<String> seededIds) {
        if (seededIds.isEmpty()) {
            return;
        }
        try {
            Object[] members = seededIds.toArray();
            redisTemplate.opsForZSet().remove(RiderLocationStore.RIDERS_GEO_KEY, members);
            redisTemplate.opsForZSet().remove(RiderLocationStore.RIDERS_LAST_SEEN_KEY, members);
        } catch (RuntimeException cleanupEx) {
            log.warn("Redis cleanup after partial seeding failure did not complete ({})",
                    cleanupEx.getClass().getSimpleName());
        }
    }
}
