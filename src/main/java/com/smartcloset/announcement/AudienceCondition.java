package com.smartcloset.announcement;

import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** One audience condition type (design 4.5), registered by {@link #type()} in {@link AnnouncementAudience}. */
public interface AudienceCondition {
    /** Where an estimate counts accounts: a fragment over {@code closet_user u} (null: no restriction) and whether it is only a guess. */
    record Estimate(String where, List<Object> args, boolean approximate) {
        public static final Estimate NONE = new Estimate(null, List.of(), false);
        public static final Estimate IGNORED = new Estimate(null, List.of(), true);
    }

    String type();
    /** The stored form of a valid condition (known fields only); throws IllegalArgumentException with a message otherwise. */
    ObjectNode normalize(JsonNode node);
    boolean matches(JsonNode node, AudienceSubject subject);
    Estimate estimate(JsonNode node, long nowMs, boolean billingOn);
}
