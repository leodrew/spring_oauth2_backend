package com.example.epmmformquery.canary;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The pilot roster, re-read from a mounted ConfigMap on a fixed interval.
 *
 * The file is one preferred_username per line; blank lines and lines starting
 * with a hash are ignored. Names are folded to lower case on both sides of the
 * comparison.
 *
 * WHY POLL A FILE INSTEAD OF WATCHING THE K8S API: the ServiceAccount sets
 * automountServiceAccountToken false, so nothing in this pod can talk to the
 * API server. Reaching for Spring Cloud Kubernetes would mean granting that
 * token and the RBAC to go with it — a large permission change to save a
 * handful of lines. kubelet already syncs the ConfigMap into the mounted
 * directory within about a minute; polling it is enough.
 */
@Component
public class CanaryPilotRoster {

    private static final Logger log = LoggerFactory.getLogger(CanaryPilotRoster.class);

    private final CanaryProperties props;

    /** Unreadable roster resolves to the empty set: nobody is routed to canary. */
    private volatile Set<String> users = Set.of();

    /** Last raw file content, used to skip re-parsing when nothing changed. */
    private volatile String lastRaw = null;

    public CanaryPilotRoster(CanaryProperties props) {
        this.props = props;
    }

    /**
     * WHY COMPARE CONTENT RATHER THAN mtime: a ConfigMap volume is updated by
     * atomically re-pointing the ..data symlink, and what that does to the
     * mtime the JVM observes has varied between kubelet versions. The roster is
     * a few hundred bytes; comparing the bytes is both cheaper to reason about
     * and immune to that.
     *
     * Requires EnableScheduling, which SecurityConfig already declares. Note
     * that the scheduler pool is shared with ScheduledTokenRefreshTask, which
     * is why application.yml raises spring.task.scheduling.pool.size to 2 —
     * otherwise a slow Keycloak call would delay roster reloads behind it.
     */
    @Scheduled(fixedDelayString = "${app.canary.roster-reload-ms:30000}", initialDelay = 0)
    void reload() {
        try {
            Path file = props.getRosterFile();

            if (!Files.exists(file)) {
                // An absent file is an unambiguous signal (the ConfigMap is
                // mounted optional, so this is the normal state when no pilot
                // is running). Clear the roster.
                if (lastRaw != null) {
                    log.warn("canary roster file disappeared: {} — roster cleared", file);
                    users = Set.of();
                    lastRaw = null;
                }
                return;
            }

            String raw = Files.readString(file, StandardCharsets.UTF_8);
            if (raw.equals(lastRaw)) {
                return;
            }

            Set<String> next = raw.lines()
                    .map(String::trim)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .map(line -> line.toLowerCase(Locale.ROOT))
                    .collect(Collectors.toUnmodifiableSet());

            users = next;
            lastRaw = raw;
            log.info("canary pilot roster reloaded: {} user(s)", next.size());

        } catch (Exception e) {
            // A transient IO error is not evidence that the roster is empty —
            // keep serving the previous one. Only a missing file (handled
            // above) clears it.
            log.warn("canary roster reload failed, keeping previous roster", e);
        }
    }

    public boolean contains(String username) {
        return username != null && users.contains(username.toLowerCase(Locale.ROOT));
    }

    public int size() {
        return users.size();
    }
}
