package com.example.epmmformquery.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.epmmformquery.canary.CanaryProperties;

/**
 * Unauthenticated diagnostic ping: {"status":"ok","track":"stable|canary"}.
 *
 * WHY THIS EXISTS. It is the first command in every runbook ("if this 404s,
 * path resolution is broken") and, with canary routing, the cheapest way to
 * see which track a given cookie/route actually lands on. Before this class
 * the path was permitAll in SecurityConfig with no handler behind it, so the
 * documented check answered 404 on a perfectly healthy pod — the opposite of
 * what the runbook told the operator it meant.
 *
 * WHAT MUST STAY TRUE.
 *
 * 1. permitAll. It relies on the existing {@code contextPrefix + "/rs/gui/ping"}
 *    entry in SecurityConfig. Behind login, an anonymous /rs/** call gets the
 *    F2 401, and the ping would stop telling routing problems from auth ones.
 *
 * 2. No request data, no session. The method takes no parameters and never
 *    touches HttpSession, so nothing a caller sends can be reflected and a
 *    curl loop cannot fill a pod's memory with anonymous sessions (sessions
 *    are per-pod and in-memory — see CLAUDE.md "Critical constraints").
 *    PingControllerTest asserts getSession(false) stays null.
 *
 * 3. no-store. The answer to "which track served this?" is only true for the
 *    response it is on; a cached copy would report the first track forever.
 *
 * The full path is spelled out from app.context-prefix because this app sets
 * no server.servlet.context-path (deliberately; see CLAUDE.md). The track is
 * read from CanaryProperties — the same value UserInfo reports to the SPA —
 * rather than from APP_TRACK directly, so the ping can never disagree with
 * the routing code about which pod it is.
 */
@RestController
public class PingController {

    private final CanaryProperties canary;

    public PingController(CanaryProperties canary) {
        this.canary = canary;
    }

    @GetMapping(value = "${app.context-prefix:/gui_epmmFormQuery}/rs/gui/ping",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> ping() {
        // LinkedHashMap keeps the documented key order stable for humans
        // reading curl output; consumers must not depend on it.
        Map<String, String> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("track", canary.getTrack());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(body);
    }
}
