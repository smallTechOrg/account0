# account0 image for Cloud Run. Built by Cloud Build (`gcloud run deploy --source .`); see deploy/deploy.sh.
# One container, two processes (deploy/start.sh):
#   - Spring Boot backend (JRE 25) on 127.0.0.1:${ACCOUNT0_PORT:-8710}, never exposed directly;
#   - Next.js standalone server (Node 22.16) on 0.0.0.0:$PORT (8080), proxying /api/**, /mcp, /auth/**, /health to the
#     backend (frontend/next.config.mjs rewrites, backend origin fixed at build time by ACCOUNT0_BACKEND_URL).

# --- backend: Gradle bootJar with the committed wrapper (toolchain = Java 25, build.gradle) -----------------------
FROM eclipse-temurin:25-jdk AS backend
WORKDIR /build/backend
# Wrapper + build scripts first: the Gradle distribution and dependencies are a cached layer until they change.
COPY backend/gradlew backend/settings.gradle backend/build.gradle ./
COPY backend/gradle ./gradle
RUN chmod +x gradlew && (./gradlew --no-daemon -q dependencies > /dev/null || true)
COPY backend/src/main ./src/main
RUN ./gradlew --no-daemon -q bootJar \
    && cp build/libs/account0-*.jar /build/account0.jar

# --- frontend: Next.js standalone build (Node 22.16, as .tool-versions) --------------------------------------------
FROM node:22.16.0-bookworm-slim AS frontend
WORKDIR /build/frontend
ENV NEXT_TELEMETRY_DISABLED=1
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
# Rewrites are compiled into the standalone server at build time: the backend is the JVM in the same container.
ARG ACCOUNT0_BACKEND_URL=http://127.0.0.1:8710
ENV ACCOUNT0_BACKEND_URL=${ACCOUNT0_BACKEND_URL}
RUN npx next build \
    && test -f .next/standalone/server.js \
    && cp -r .next/static .next/standalone/.next/static \
    && if [ -d public ]; then cp -r public .next/standalone/public; fi

# --- runtime: JRE 25 + the node binary from the same Node 22.16 image ----------------------------------------------
FROM node:22.16.0-bookworm-slim AS node
FROM eclipse-temurin:25-jre
COPY --from=node /usr/local/bin/node /usr/local/bin/node
RUN node --version \
    && useradd --system --uid 10001 --no-create-home account0 \
    && mkdir -p /tmp/account0 && chown account0 /tmp/account0
WORKDIR /app
COPY --from=backend /build/account0.jar /app/account0.jar
COPY --from=frontend --chown=account0 /build/frontend/.next/standalone /app/frontend
COPY deploy/start.sh /app/start.sh
# Cloud Run has no durable disk: SQLite scratch/temp files go to /tmp; documents go to GCS when
# ACCOUNT0_DOCUMENTS_BUCKET is set (deploy.sh sets it). JVM sized for the 2 GiB instance (Node gets the rest).
ENV ACCOUNT0_DATA_DIR=/tmp/account0 \
    ACCOUNT0_INBOX_DIR=/tmp/account0/inbox \
    ACCOUNT0_PORT=8710 \
    NODE_ENV=production \
    NEXT_TELEMETRY_DISABLED=1 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError" \
    PORT=8080
USER account0
EXPOSE 8080
ENTRYPOINT ["bash", "/app/start.sh"]
