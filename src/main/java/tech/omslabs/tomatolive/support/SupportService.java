package tech.omslabs.tomatolive.support;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;
import tech.omslabs.tomatolive.order.OrderStatus;
import tech.omslabs.tomatolive.support.DelayPolicy.DelayReason;
import tech.omslabs.tomatolive.support.DelayPolicy.RiderConnectivity;
import tech.omslabs.tomatolive.support.OrderTools.OrderFacts;
import tech.omslabs.tomatolive.support.ToolRouter.RouteDecision;
import tech.omslabs.tomatolive.support.ToolRouter.SupportTool;

/**
 * Orchestrates authorized, grounded AI customer support and direct administrative delay diagnostics.
 *
 * All customer-facing answers are constructed deterministically in Java from verified backend facts.
 * Gemini only selects the read-only tool intent; no unrestricted LLM text ever reaches customers.
 */
@Service
public class SupportService {

    public record SupportResponse(
            @JsonProperty("order_id") UUID orderId,
            OrderStatus status,
            String answer,
            @JsonProperty("delay_reason") DelayReason delayReason
    ) {
    }

    public record SupportOutcome(SupportResponse response, String routerSource, SupportTool tool) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AdminDelayEvidence(
            @JsonProperty("payment_status") String paymentStatus,
            @JsonProperty("has_active_assignment") boolean hasActiveAssignment,
            @JsonProperty("rider_connectivity") RiderConnectivity riderConnectivity,
            @JsonProperty("accepted_elapsed_seconds") Long acceptedElapsedSeconds,
            @JsonProperty("picked_up_elapsed_seconds") Long pickedUpElapsedSeconds,
            @JsonProperty("latest_dispatch_job_status") String latestDispatchJobStatus,
            @JsonProperty("latest_dispatch_error") String latestDispatchError,
            @JsonProperty("expired_offer_count") long expiredOfferCount,
            @JsonProperty("has_valid_pending_offer") boolean hasValidPendingOffer,
            @JsonProperty("eta_seconds") Long etaSeconds
    ) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AdminDelayDiagnosticsResponse(
            @JsonProperty("order_id") UUID orderId,
            OrderStatus status,
            @JsonProperty("delay_reason") DelayReason delayReason,
            AdminDelayEvidence evidence
    ) {
    }

    private final OrderTools orderTools;
    private final ToolRouter toolRouter;

    public SupportService(OrderTools orderTools, ToolRouter toolRouter) {
        this.orderTools = orderTools;
        this.toolRouter = toolRouter;
    }

    public SupportOutcome ask(Identity identity, UUID orderId, String question) {
        // 1. Enforce order ownership BEFORE contacting the external AI provider.
        orderTools.authorize(orderId, identity.actorId());

        // 2. Select read-only intent via Gemini or local fallback (no DB transaction held).
        RouteDecision decision = toolRouter.route(question);
        SupportTool tool = decision.tool();

        // 3. Execute authorized Java tool (repeats ownership check against PostgreSQL).
        OrderFacts facts = switch (tool) {
            case GET_ORDER_PROGRESS -> orderTools.progress(orderId, identity.actorId());
            case DIAGNOSE_DELAY -> orderTools.diagnose(orderId, identity.actorId());
        };

        // 4. Construct deterministic grounded answer strictly from verified facts.
        String answer = buildAnswer(tool, facts);
        SupportResponse response = new SupportResponse(
                facts.orderId(),
                facts.status(),
                answer,
                facts.delayReason());
        return new SupportOutcome(response, decision.source(), tool);
    }

    public AdminDelayDiagnosticsResponse diagnoseForAdmin(UUID orderId) {
        OrderFacts facts = orderTools.operations(orderId);
        AdminDelayEvidence evidence = new AdminDelayEvidence(
                facts.evidence().paymentStatus(),
                facts.evidence().hasActiveAssignment(),
                facts.evidence().riderConnectivity(),
                facts.evidence().acceptedElapsedSeconds(),
                facts.evidence().pickedUpElapsedSeconds(),
                facts.evidence().latestDispatchJobStatus(),
                facts.evidence().latestDispatchError(),
                facts.evidence().expiredOfferCount(),
                facts.evidence().hasValidPendingOffer(),
                facts.etaSeconds());
        return new AdminDelayDiagnosticsResponse(
                facts.orderId(),
                facts.status(),
                facts.delayReason(),
                evidence);
    }

    static String buildAnswer(SupportTool tool, OrderFacts facts) {
        StringBuilder sb = new StringBuilder();
        switch (facts.status()) {
            case PLACED -> {
                sb.append("Your order has been placed.");
                if ("PENDING".equals(facts.paymentStatus())) {
                    sb.append(" Payment confirmation is still pending.");
                } else if ("SUCCEEDED".equals(facts.paymentStatus())) {
                    sb.append(" Payment has succeeded and we are waiting for the restaurant to accept.");
                } else if ("FAILED".equals(facts.paymentStatus())) {
                    sb.append(" Payment did not succeed.");
                }
            }
            case ACCEPTED -> sb.append("The restaurant accepted your order and has yet to mark it ready.");
            case READY -> {
                if (facts.hasActiveAssignment()) {
                    sb.append("Your food is ready and a rider is assigned for pickup.");
                } else {
                    sb.append("Your food is ready. No rider is assigned yet.");
                }
            }
            case PICKED_UP -> sb.append("Your order has been picked up.");
            case DELIVERED -> sb.append("Your order has been delivered.");
            case CANCELLED -> sb.append("Your order was cancelled.");
        }

        if (facts.hasActiveAssignment() && !facts.isTerminal()) {
            if (facts.riderConnectivity() == RiderConnectivity.OFFLINE) {
                sb.append(" Your assigned rider's live location is currently offline.");
            } else if (facts.riderConnectivity() == RiderConnectivity.UNAVAILABLE) {
                sb.append(" Live rider location is temporarily unavailable.");
            }
        }

        if (!facts.isTerminal() && facts.etaSeconds() != null) {
            if (facts.etaSeconds() <= 0L) {
                sb.append(" Estimated arrival in under 1 min.");
            } else {
                long minutes = (facts.etaSeconds() + 59L) / 60L;
                sb.append(" Estimated arrival in about ").append(minutes).append(" min.");
            }
        }

        if (tool == SupportTool.DIAGNOSE_DELAY && !facts.isTerminal()) {
            sb.append(' ').append(describeDelayReason(facts.delayReason()));
        }

        return sb.toString();
    }

    private static String describeDelayReason(DelayReason reason) {
        return switch (reason) {
            case PAYMENT_PENDING -> "Current delay reason: payment confirmation is still pending.";
            case RESTAURANT_PREPARATION -> "Current delay reason: the restaurant is still preparing your order.";
            case NO_AVAILABLE_RIDER -> "Current delay reason: no eligible rider was available during the latest dispatch search.";
            case RIDER_ACCEPTANCE_TIMEOUT -> "Current delay reason: the previous delivery offer expired before a rider accepted.";
            case RIDER_OFFLINE -> "Current delay reason: your assigned rider has no recent location heartbeat.";
            case DELIVERY_DELAY -> "Current delay reason: delivery transit time has exceeded the expected window.";
            case UNKNOWN -> "No confirmed delay reason is available from current order records.";
        };
    }
}
