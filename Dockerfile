# One recipe for every Java service. compose.prod.yaml builds it once per service with MODULE set:
#   docker build --build-arg MODULE=order-service -t stocks/order-service .
#
# Two stages. The first has Maven and the JDK and builds all modules; the second is only a Java runtime plus one jar.
# BuildKit caches the first stage, so eleven services cost one Maven build, and the images people run carry no
# compiler, no source code and no Maven cache.

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
# --mount=type=cache keeps downloaded dependencies between builds without putting them in any image.
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q package -DskipTests \
      -pl auth-service,ledger-service,engine-service,order-service,market-data,history-service,strategy-service,options-service,agent-service,gateway-service,simulator -am

FROM eclipse-temurin:21-jre AS service
ARG MODULE
# Not root: if a service is ever broken into, the attacker is a nobody inside the container.
RUN useradd --system --uid 10001 app
COPY --from=build /src/${MODULE}/target/${MODULE}-*-SNAPSHOT.jar /app/app.jar
USER app
# The container's memory limit is the budget; -Xmx is set per service in compose.prod.yaml (JAVA_TOOL_OPTIONS).
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
