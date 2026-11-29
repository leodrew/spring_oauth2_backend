# syntax=docker/dockerfile:1
# =============================================================================
# pmc-epmmformquerygui — React jar-surgery image.
#
# The SPA is NOT built by Maven. Maven produces a jar carrying only a
# placeholder index.html; this build unzips that jar, drops the real bundle in,
# and re-zips it. Extracted from §14 of pmc-epmmformquerygui-COMPLETE.md.
#
# Two knobs:
#   REACT_BUILD_DIR  (SOURCE, varies)   the folder `npm run build` emits.
#                                       Vite=dist, old CRA=build, custom=out, ...
#                                       Override: --build-arg REACT_BUILD_DIR=build
#   STATIC_DIR       (DEST, constant)   the fixed folder inside the jar the SPA
#                                       always lands in, under PROJECT_NAME.
#                                       IT IS NOT FREE TO CHOOSE — see below.
#
# Result (defaults): whatever React emits ends up at
#   <classes>/gui_epmmFormQuery/web/    => classpath:/gui_epmmFormQuery/web/
# which is exactly what the application reads, so resource-location is stable no
# matter which React tool built the bundle.
#
# Build context = repo root:
#   (cd backend && mvn -B clean package -DskipTests -P !local-build-dir)
#   docker build -f Dockerfile -t <registry>/pmc-epmmformquerygui:${TAG} .
#   # older CRA project:
#   docker build --build-arg REACT_BUILD_DIR=build -f Dockerfile -t ... .
#
# PREREQUISITE: stage 1 builds from `frontend/` in the build context. The SPA
# source does not live in this repo — check it out (or copy the built bundle in)
# at ./frontend before building, or the first COPY fails.
# =============================================================================

# Global args (re-declared in each stage that uses them).
ARG PROJECT_NAME=gui_epmmFormQuery
ARG REACT_BUILD_DIR=dist

# PROJECT_NAME/STATIC_DIR MUST EQUAL app.frontend.classpath-base IN
# backend/src/main/resources/application.yml (gui_epmmFormQuery/web). These two
# are one setting written in two files, and every disagreement between them is
# silent: the jar builds, the container starts, /actuator/health is UP, /rs/**
# answers, and only the pages 404 — which, coming out of the SPA fallback in
# WebAppConfig, reads as an ordinary missing route. This file previously carried
# `dist` here, which would have 404'd the entire SPA. If you change either side,
# change both; the verification step below fails the build when they drift.
ARG STATIC_DIR=web

# The path the APPLICATION reads, copied verbatim from app.frontend.classpath-base.
# Verification greps THIS rather than the ${PROJECT_NAME}/${STATIC_DIR} it just
# injected into — a check written in terms of the variables it is checking proves
# only that `cp` worked, and passes just as happily when the destination is wrong.
ARG APP_CLASSPATH_BASE=gui_epmmFormQuery/web

# ---- Stage 1: build React, normalize the output folder to "dist" ------------
FROM node:20-alpine AS frontend
ARG REACT_BUILD_DIR
WORKDIR /frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
# vite.config.ts (or your tool) must set the base URL to the SERVED url-prefix,
# i.e. '/gui_epmmFormQuery/web/' — NOT the internal STATIC_DIR name.
COPY frontend/ ./
RUN npm run build \
 && if [ "${REACT_BUILD_DIR}" != "dist" ]; then \
        echo "Normalizing build output '${REACT_BUILD_DIR}' -> 'dist'"; \
        rm -rf dist && mv "${REACT_BUILD_DIR}" dist; \
    fi
# => /frontend/dist now holds the bundle regardless of the tool's folder name.

# ---- Stage 2: jar surgery (needs the `jar` tool => JDK) ----------------------
FROM eclipse-temurin:17-jdk AS assembler
ARG PROJECT_NAME
ARG STATIC_DIR
ARG APP_CLASSPATH_BASE
WORKDIR /userapp/src

COPY backend/target/*.jar EPMM-snapshot.jar
COPY --from=frontend /frontend/dist/ /tmp/spa/

# Unzip -> inject into the FIXED destination -> verify -> re-zip.
#  - auto-detect fat-jar (BOOT-INF/classes) vs plain-jar (root) base;
#  - destination is always <base>/${PROJECT_NAME}/${STATIC_DIR};
#  - -0 (store) keeps nested BOOT-INF/lib jars uncompressed for the loader;
#  - -M + the '*' glob preserves the original executable manifest.
#
# The verification compares CONTENT, not just presence. Presence alone proves
# nothing here: backend/src/main/resources/${APP_CLASSPATH_BASE}/index.html is a
# committed placeholder, so the application's read path always holds an
# index.html — including when the bundle was injected somewhere else entirely.
# Asserting that the file the app reads is byte-identical to the one the
# frontend build emitted is the only form of this check that can fail.
RUN jar -xf EPMM-snapshot.jar \
 && rm -f EPMM-snapshot.jar \
 && if [ -d BOOT-INF/classes ]; then BASE="BOOT-INF/classes"; else BASE="."; fi \
 && DEST="${BASE}/${PROJECT_NAME}/${STATIC_DIR}" \
 && echo "Injecting SPA into ${DEST}" \
 && mkdir -p "${DEST}" \
 && cp -r /tmp/spa/. "${DEST}/" \
 && READS="${BASE}/${APP_CLASSPATH_BASE}/index.html" \
 && echo "Verifying the application's own read path: ${READS}" \
 && { cmp -s /tmp/spa/index.html "${READS}" \
      || { echo "FAILED: ${READS} is missing, or is still the placeholder."; \
           echo "  injected into : ${PROJECT_NAME}/${STATIC_DIR}"; \
           echo "  app reads from: ${APP_CLASSPATH_BASE} (app.frontend.classpath-base)"; \
           echo "  Those two must be equal. Fix STATIC_DIR or application.yml."; \
           exit 1; }; } \
 && jar -cfM0 /userapp/EPMM-snapshot.jar * \
 && echo "Repackaged. Verifying SPA entry:" \
 && jar -tf /userapp/EPMM-snapshot.jar | grep "${APP_CLASSPATH_BASE}/index.html"

# ---- Stage 3: runtime --------------------------------------------------------
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=assembler /userapp/EPMM-snapshot.jar app.jar

# NOTE: this image deliberately sets NO SPRING_CONFIG_LOCATION. The Deployment
# supplies it (track-a: file:/app/config/application.yml, mounted from the
# ConfigMap). It has *replace* semantics, not merge: the classpath
# application.yml is ignored entirely, so the mounted file must be complete —
# every key the app needs, not just the overrides (dev/k8s CANARY-COMPLETE
# App. C). An image default here used to point at a different path
# (/config/application.yaml) than the Deployments, so a bare `docker run`
# silently disagreed with the pod. Without it, `docker run` falls back to the
# jar's own application.yml, which is the honest default.

# UID/GID 1000 to match the Deployments' runAsUser/fsGroup 1000, so files and
# mounts behave the same under `docker run` as in the pod. Do NOT
# `useradd -u 1000`: eclipse-temurin:17-jre is Ubuntu (noble), which already
# ships UID 1000 (user `ubuntu`), and useradd fails the build on a taken UID.
# A numeric USER needs no passwd entry anyway.
USER 1000:1000

# 8080 = application, 8081 = management port (actuator/Prometheus, US-009).
EXPOSE 8080 8081
ENTRYPOINT ["java", "-jar", "app.jar"]
