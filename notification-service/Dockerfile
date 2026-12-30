# syntax=docker/dockerfile:1
#
# Production image for notification-service. Build the jar first from the repository root, then the image
# from this module directory (deploy/k8s/README.md):
#
#     mvn -B -pl notification-service -am package -DskipTests
#     docker build -t ems/notification-service:<version> notification-service
#
# Layered: dependencies change rarely and sit in their own image layers below the
# application classes, so a code-only change ships a small layer.
#
# Configuration is explicit and external. The image defaults SPRING_PROFILES_ACTIVE to
# production (never the development profile application.yml falls back to) and carries no
# .env file and no credential; everything else comes from the environment.
#
# Ports: 8091 application, 18091 management (/actuator/health/{liveness,readiness}, /actuator/prometheus).
# Shutdown: java is PID 1 (exec form) and receives SIGTERM directly; Spring Boot's graceful
# shutdown drains in-flight requests within spring.lifecycle.timeout-per-shutdown-phase.

ARG JAVA_IMAGE=eclipse-temurin:21.0.13.1_2-jre-noble

FROM ${JAVA_IMAGE} AS layers
WORKDIR /build
ARG JAR_FILE=target/notification-service-0.0.1-SNAPSHOT.jar
COPY ${JAR_FILE} application.jar
RUN java -Djarmode=tools -jar application.jar extract --layers --destination extracted

FROM ${JAVA_IMAGE}
# A fixed, unprivileged uid with no login shell or home, so Kubernetes' runAsNonRoot can verify it.
RUN groupadd --system --gid 10001 ems \
    && useradd --system --uid 10001 --gid ems --no-create-home --shell /usr/sbin/nologin ems
WORKDIR /application
COPY --from=layers /build/extracted/dependencies/ ./
COPY --from=layers /build/extracted/spring-boot-loader/ ./
COPY --from=layers /build/extracted/snapshot-dependencies/ ./
COPY --from=layers /build/extracted/application/ ./

ENV SPRING_PROFILES_ACTIVE=production \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -Djava.io.tmpdir=/tmp"

USER 10001:10001
EXPOSE 8091 18091

ENTRYPOINT ["java", "-jar", "application.jar"]
