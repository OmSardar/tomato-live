package tech.omslabs.tomatolive.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tech.omslabs.tomatolive.order.OrderStatus;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore;
import tech.omslabs.tomatolive.support.DelayPolicy.DelayReason;
import tech.omslabs.tomatolive.support.DelayPolicy.RiderConnectivity;
import tech.omslabs.tomatolive.support.OrderTools.OrderFacts;
import tech.omslabs.tomatolive.tracking.EtaCalculator;

class OrderToolsTest {

    @Test
    @SuppressWarnings("unchecked")
    void distinguishesRedisFailureFromConfirmedOfflineRider() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RiderLocationStore locations = mock(RiderLocationStore.class);
        EtaCalculator eta = new EtaCalculator(20.0, 1.25, Duration.ofSeconds(120));
        DelayPolicy policy = new DelayPolicy(Duration.ofMinutes(15), Duration.ofMinutes(30));

        UUID orderId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();

        ResultSet rs = mock(ResultSet.class);
        when(rs.getObject("order_id", UUID.class)).thenReturn(orderId);
        when(rs.getString("status")).thenReturn("PICKED_UP");
        when(rs.getString("payment_status")).thenReturn("SUCCEEDED");
        when(rs.getObject("active_rider_id", UUID.class)).thenReturn(riderId);
        when(rs.getDouble("rest_lat")).thenReturn(22.5726);
        when(rs.getDouble("rest_lng")).thenReturn(88.3639);
        when(rs.getDouble("del_lat")).thenReturn(22.5800);
        when(rs.getDouble("del_lng")).thenReturn(88.3700);
        when(rs.getObject("accepted_elapsed_seconds", Long.class)).thenReturn(900L);
        when(rs.getObject("picked_up_elapsed_seconds", Long.class)).thenReturn(300L);
        when(rs.getString("latest_dispatch_job_status")).thenReturn("COMPLETED");
        when(rs.getString("latest_dispatch_error")).thenReturn(null);
        when(rs.getLong("expired_offer_count")).thenReturn(0L);
        when(rs.getBoolean("has_valid_pending_offer")).thenReturn(false);

        when(jdbc.query(anyString(), any(RowMapper.class), any(), any()))
                .thenAnswer(inv -> {
                    RowMapper<?> mapper = inv.getArgument(1);
                    return List.of(mapper.mapRow(rs, 0));
                });
        when(locations.current(riderId)).thenThrow(new RedisConnectionFailureException("redis down"));

        OrderTools tools = new OrderTools(jdbc, locations, eta, policy);
        OrderFacts facts = tools.read(orderId, customerId);

        assertEquals(OrderStatus.PICKED_UP, facts.status());
        assertEquals(RiderConnectivity.UNAVAILABLE, facts.riderConnectivity());
        assertEquals(DelayReason.UNKNOWN, facts.delayReason());
        assertNull(facts.riderPosition());
        assertNull(facts.etaSeconds());

        String answer = SupportService.buildAnswer(ToolRouter.SupportTool.DIAGNOSE_DELAY, facts);
        assertEquals(
                "Your order has been picked up. Live rider location is temporarily unavailable. "
                        + "No confirmed delay reason is available from current order records.",
                answer);
    }
}
