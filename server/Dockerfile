FROM maven:3.9.9-eclipse-temurin-17 AS build

WORKDIR /workspace

COPY server/pom.xml server/pom.xml
COPY server/src server/src

RUN mvn --batch-mode --no-transfer-progress \
    -f server/pom.xml \
    -DskipTests \
    package

FROM eclipse-temurin:17-jre

RUN groupadd --system --gid 10001 yutmaru \
    && useradd --system --uid 10001 --gid yutmaru --home-dir /app --create-home yutmaru

WORKDIR /app

COPY --from=build --chown=yutmaru:yutmaru \
    /workspace/server/target/yutmaru-server-0.1.0-SNAPSHOT.jar \
    /app/yutmaru-server.jar

USER yutmaru

EXPOSE 8080

ENV SPRING_PROFILES_ACTIVE=local

ENTRYPOINT ["java", "-jar", "/app/yutmaru-server.jar"]
