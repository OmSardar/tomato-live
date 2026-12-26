package tech.omslabs.tomatolive.support;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Separates external AI tool selection from backend business logic.
 * Exactly two read-only, zero-argument tools are permitted.
 */
public interface ToolRouter {

    String SOURCE_GEMINI = "gemini";
    String SOURCE_LOCAL = "local";

    enum SupportTool {
        GET_ORDER_PROGRESS("get_order_progress"),
        DIAGNOSE_DELAY("diagnose_delay");

        private final String wireName;

        SupportTool(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static Optional<SupportTool> fromWireName(String name) {
            if (name == null || name.isBlank()) {
                return Optional.empty();
            }
            for (SupportTool tool : values()) {
                if (tool.wireName.equals(name)) {
                    return Optional.of(tool);
                }
            }
            return Optional.empty();
        }
    }

    record RouteDecision(SupportTool tool, String source) {
        public RouteDecision {
            if (tool == null) {
                throw new IllegalArgumentException("SupportTool must not be null.");
            }
            if (!SOURCE_GEMINI.equals(source) && !SOURCE_LOCAL.equals(source)) {
                throw new IllegalArgumentException("Unsupported router source: " + source);
            }
        }
    }

    List<String> DELAY_KEYWORDS = List.of(
            "late",
            "delay",
            "delayed",
            "slow",
            "taking so long",
            "taking too long",
            "take so long",
            "why is my",
            "stuck",
            "overdue",
            "wait",
            "waiting",
            "no rider",
            "offline",
            "timeout",
            "expired",
            "hold up",
            "holdup"
    );

    RouteDecision route(String question);

    default boolean isGeminiConfigured() {
        return false;
    }

    /**
     * Deterministic intent-only fallback. Never decides factual order status, ETA, or delay reason.
     */
    static RouteDecision localFallback(String question) {
        String normalized = question == null ? "" : question.toLowerCase(Locale.ROOT);
        for (String keyword : DELAY_KEYWORDS) {
            if (normalized.contains(keyword)) {
                return new RouteDecision(SupportTool.DIAGNOSE_DELAY, SOURCE_LOCAL);
            }
        }
        return new RouteDecision(SupportTool.GET_ORDER_PROGRESS, SOURCE_LOCAL);
    }
}
