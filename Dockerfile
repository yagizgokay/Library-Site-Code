# Library Site: runtime image (LIB-3)
# Packages the jar that CI already built and tested in "Build & Test" (target/library-site.jar);
# nothing is recompiled here, so the deployed binary is the tested binary (review PR-LIB-3 comment 2).
# Build:  ./mvnw -B clean verify && docker build --build-arg GIT_COMMIT=$(git rev-parse HEAD) \
#           --build-arg VERSION=0.1.0 -t library-site:0.1.0-$(git rev-parse --short=7 HEAD) .
# For a build without a local JDK use Dockerfile.build (multi-stage, compiles inside Docker).
FROM eclipse-temurin:21-jre

ARG GIT_COMMIT=unknown
ARG VERSION=unknown
LABEL org.opencontainers.image.title="library-site" \
      org.opencontainers.image.revision="${GIT_COMMIT}" \
      org.opencontainers.image.version="${VERSION}"

RUN apt-get update \
 && apt-get install -y --no-install-recommends curl \
 && rm -rf /var/lib/apt/lists/* \
 && groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid app --no-create-home app
WORKDIR /app
COPY --chown=app:app target/library-site.jar app.jar
USER app
EXPOSE 8080
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75"
HEALTHCHECK --interval=15s --timeout=3s --start-period=40s --retries=3 \
  CMD curl -fsS http://localhost:8080/actuator/health | grep -q '"status":"UP"' || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
