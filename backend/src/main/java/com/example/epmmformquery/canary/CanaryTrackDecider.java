package com.example.epmmformquery.canary;

import org.springframework.stereotype.Component;

/**
 * The routing state machine. Both the login-time switch and the request-time
 * eviction filter run through this one method, so the two can never disagree.
 *
 * <pre>
 * enabled | track  | on roster | has cookie | action
 * --------+--------+-----------+------------+--------------------
 *  off    | canary |     -     |    yes     | EVICT_TO_STABLE
 *  off    | any    |     -     |     -      | NONE
 *  on     | stable |    yes    |     no     | SWITCH_TO_CANARY
 *  on     | stable |    yes    |    yes     | NONE   (loop guard)
 *  on     | stable |    no     |     -      | NONE
 *  on     | canary |    yes    |     -      | NONE
 *  on     | canary |    no     |     -      | EVICT_TO_STABLE
 * </pre>
 *
 * The table converges: whatever a redirect leads to, the request after it
 * lands on a NONE row, so no pair of states can bounce a user back and forth.
 *
 * Operating contract: deployed, BOTH tracks run with enabled=on, so the rows
 * that matter in production are the "on" rows and the roster is the live
 * switch — stable switches rostered users at login, canary evicts everyone
 * else. The "off" rows are the jar default (routes nobody) and the canary's
 * wind-down drain (after the roster has been emptied and has propagated).
 *
 * Each pod reloads the roster on its own clock, so for up to ~90s after a
 * removal stable can still list a user canary no longer does. That skew costs
 * at most two hops, once (SWITCH on stable, EVICT on canary): back on stable
 * the user's session from that login is still valid, so the decider is not
 * consulted again, and the eviction filter never runs on stable. There is
 * deliberately no back-off cookie for this; see
 * CanaryTrackDeciderTest#rosterRemovalConvergesWithinTwoHops.
 */
@Component
public class CanaryTrackDecider {

    private final CanaryProperties props;
    private final CanaryPilotRoster roster;

    public CanaryTrackDecider(CanaryProperties props, CanaryPilotRoster roster) {
        this.props = props;
        this.roster = roster;
    }

    /**
     * @param username        roster key, resolved via {@link CanaryUsernames#of}.
     *                        Null (identity unknown) is treated as "not on the
     *                        roster", so callers must not reach this method with
     *                        a null username on a request they intend to evict —
     *                        see CanaryEvictionFilter, which passes such
     *                        requests through untouched.
     * @param hasCanaryCookie whether the request already carries the routing cookie
     */
    public CanaryAction decide(String username, boolean hasCanaryCookie) {
        boolean onCanary = props.isCanaryTrack();

        // Master switch off: the canary side drains anyone still holding a
        // cookie, the stable side does nothing at all. This is what makes
        // turning the canary off self-healing (flip the env var, users leave
        // on their next navigation) instead of an outage.
        if (!props.isEnabled()) {
            return (onCanary && hasCanaryCookie) ? CanaryAction.EVICT_TO_STABLE : CanaryAction.NONE;
        }

        boolean pilot = roster.contains(username);

        if (!onCanary) {
            return (pilot && !hasCanaryCookie) ? CanaryAction.SWITCH_TO_CANARY : CanaryAction.NONE;
        }
        return pilot ? CanaryAction.NONE : CanaryAction.EVICT_TO_STABLE;
    }

    /** Eviction cause when the canary is being wound down (master switch off). */
    public static final String CAUSE_MASTER_SWITCH_OFF = "master-switch-off";

    /** Eviction cause when the user is no longer on the pilot roster. */
    public static final String CAUSE_ROSTER_REMOVAL = "roster-removal";

    /**
     * Why an {@link CanaryAction#EVICT_TO_STABLE} returned by {@link #decide}
     * happened, as it appears in the {@code cause=} field of the eviction log.
     *
     * Lives here, next to the state table, because both the login-time exit
     * (CanarySwitch) and the navigation-time exit (CanaryEvictionFilter) report
     * it, and two copies of the rule would drift: one grep over the logs has to
     * mean the same thing for both. The table evicts on the canary track for
     * exactly two reasons and checks the master switch first, so a disabled
     * canary is always the switch and never the roster — even for a user who
     * is still listed.
     *
     * Only meaningful for an eviction; callers must not use it to describe any
     * other action.
     */
    public String evictionCause() {
        return props.isEnabled() ? CAUSE_ROSTER_REMOVAL : CAUSE_MASTER_SWITCH_OFF;
    }
}
