# ---- Stage 1: Build with modern Maven + JDK 21 (bypasses Maven 3.3.4 limits) ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace

# Cache dependencies first
COPY pom.xml .
RUN mvn -B -ntp dependency:go-offline

# Copy source and build Quarkus fast-jar (skip tests during container build or run in CI)
COPY src ./src
RUN mvn -B -ntp package -DskipTests

# ---- Stage 2: Minimal JRE 21 runtime ----
FROM eclipse-temurin:21-jre AS runtime
WORKDIR /app

# Run as non-root user for basic container hardening
RUN useradd -r -u 10001 quarkus
USER quarkus

# Copy Quarkus fast-jar output
COPY --from=build --chown=quarkus:quarkus /workspace/target/quarkus-app/lib/ ./lib/
COPY --from=build --chown=quarkus:quarkus /workspace/target/quarkus-app/*.jar ./
COPY --from=build --chown=quarkus:quarkus /workspace/target/quarkus-app/app/ ./app/
COPY --from=build --chown=quarkus:quarkus /workspace/target/quarkus-app/quarkus/ ./quarkus/

ENV JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -Djava.util.logging.manager=org.jboss.logmanager.LogManager"
EXPOSE 8080

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -Dquarkus.http.host=0.0.0.0 -Dquarkus.http.port=${PORT:-8080} -jar /app/quarkus-run.jar"]