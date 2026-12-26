# Multi-stage build using Eclipse Temurin 21 JDK (build) and JRE (non-root UID 10001 runtime).
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app

# Copy Maven Wrapper and pom.xml first for layer-cached dependency resolution.
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -ntp -q dependency:go-offline

# Unit and integration tests execute separately via ./mvnw verify before image packaging.
COPY src/ src/
RUN ./mvnw -B -ntp -DskipTests clean package && \
    test -f /app/target/tomato-live-0.0.1-SNAPSHOT.jar && \
    cp /app/target/tomato-live-0.0.1-SNAPSHOT.jar /app/app.jar

FROM eclipse-temurin:21-jre AS runtime
WORKDIR /app

RUN groupadd --system --gid 10001 spring && \
    useradd --system --uid 10001 --gid 10001 --no-create-home spring

COPY --from=build --chown=10001:10001 /app/app.jar /app/app.jar

USER 10001:10001

ENV PORT=8080
ENV SPRING_PROFILES_ACTIVE=prod
EXPOSE 8080

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60.0", "-Duser.timezone=UTC", "-jar", "/app/app.jar"]
