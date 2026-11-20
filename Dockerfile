# syntax=docker/dockerfile:1
# One image for every role (indexer, shard, broker); docker-compose picks the command.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY analysis/pom.xml analysis/
COPY index/pom.xml index/
COPY ingest/pom.xml ingest/
COPY search/pom.xml search/
COPY proto/pom.xml proto/
COPY shard/pom.xml shard/
COPY broker/pom.xml broker/
COPY bench/pom.xml bench/
RUN --mount=type=cache,target=/root/.m2 ./mvnw -q -B dependency:go-offline -DexcludeReactor=true || true
COPY . .
RUN --mount=type=cache,target=/root/.m2 ./mvnw -q -B package -DskipTests

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /src/shard/target/shardsearch-shard.jar /src/broker/target/shardsearch-broker.jar \
     /src/ingest/target/shardsearch-indexer.jar /app/
COPY scripts/docker-index.sh /app/
ENV JAVA_TOOL_OPTIONS="-XX:+UseZGC -XX:MaxRAMPercentage=70"
EXPOSE 7000 8080
CMD ["java", "-jar", "/app/shardsearch-broker.jar"]
