package com.example.epmmformquery.canary;

/** Outcome of {@link CanaryTrackDecider#decide}. */
public enum CanaryAction {

    /** Issue the routing cookie and redirect; the next request lands on canary. */
    SWITCH_TO_CANARY,

    /** Clear the routing cookie and redirect; the next request lands on stable. */
    EVICT_TO_STABLE,

    /** Leave the request alone. */
    NONE
}
