# backend/: build and test notes

- Run Maven from `backend/`, never the repo root. Add `-o` (offline): the local repo is fully populated. The first build after a Spring Boot version bump must run online.
- Typecheck = `mvn -o -B -q test-compile`; tests = `mvn -o -B test`. `-Dtest=A,B` takes a comma list, and `-Dtest='A#method'` runs one method.
- Don't run two Maven builds at once in this tree: they share `target/` and collide.
- `target/` sits in a OneDrive folder whose sync locks files, so `clean` can fail with "Failed to delete target\classes". Set `EPMM_BUILD_DIR` (e.g. `%LOCALAPPDATA%\epmm-build`) to build outside it; the `local-build-dir` profile in `pom.xml` switches on by itself. Build the jar for `docker build` with `-P !local-build-dir`, because the Dockerfile COPYs `backend/target/*.jar`.
- Tests share cached Spring contexts. A test that mutates its context, like spring-security-test's `csrf()`, needs `@DirtiesContext` (see `CsrfConfigTest`); otherwise unrelated tests turn order-dependent.
- MockMvc has no ports. Anything about the management port 8081 needs `RANDOM_PORT` and a real HTTP client (`ManagementPortTest`).
- Test style: JUnit 5 + AssertJ, package-private classes and methods named as sentences. Assert log lines with a logback `ListAppender`. More in `ralph/patterns.md`.
- Commit messages: pass them through a heredoc (`git commit -F - <<'EOF'`), since PowerShell/bash quoting mangles `-m` strings with quotes.
- `python` is not on PATH on this machine; use `node` for scripting.
