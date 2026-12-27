FROM alpine:3.23 AS console
WORKDIR /app
COPY console/ .
RUN --mount=type=cache,target=/root/.npm \
    apk add --no-cache nodejs npm && npm ci --no-audit --no-fund && npm run build

FROM alpine:3.23 AS build
WORKDIR /app
ENV JAVA_HOME=/usr/lib/jvm/java-25-openjdk
COPY pom.xml .
COPY src src
COPY --from=console /app/dist console/dist
RUN --mount=type=cache,target=/root/.m2/repository \
    apk add --no-cache openjdk25-jdk maven && mvn -B -ntp package -DskipTests

FROM eclipse-temurin:25-jre-alpine
COPY --from=build --chown=10001:10001 /app/target/relay-1.0.0.jar /app/relay.jar
USER 10001:10001
EXPOSE 3000
ENTRYPOINT ["java","-jar","/app/relay.jar"]
