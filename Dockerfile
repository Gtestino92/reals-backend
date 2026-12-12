# syntax=docker/dockerfile:1.7

# Java 21 is the supported build and runtime baseline. Both stages use the
# eclipse-temurin 21 line, and Maven comes from the repository's Maven Wrapper
# (.mvn/wrapper/maven-wrapper.properties), so the Maven version matches local and
# CI builds and no composite maven:<version>-eclipse-temurin-<jdk> tag can change
# the JDK major. The enforcer rule in pom.xml fails the build on any other JDK.
FROM eclipse-temurin:21-jdk-jammy AS build

WORKDIR /workspace

ENV MAVEN_OPTS="-Dmaven.repo.local=/opt/maven-repository"

COPY mvnw ./
COPY .mvn .mvn

# Install the wrapper's Maven distribution in its own cacheable layer.
RUN sh ./mvnw -B --version

COPY pom.xml ./

# Keep prefetched dependencies in a layer that CI can export.
RUN sh ./mvnw -B -DskipTests dependency:go-offline

COPY src src
COPY legal-documents legal-documents

RUN sh ./mvnw -B -DskipTests package

FROM eclipse-temurin:21-jre-jammy

ARG IMAGE_REPOSITORY="ghcr.io/gtestino92/reals-backend"
ARG IMAGE_TAG="local"
ARG IMAGE_REVISION="unknown"

LABEL org.opencontainers.image.source="https://github.com/Gtestino92/reals-backend"
LABEL org.opencontainers.image.description="Reals backend service"
LABEL org.opencontainers.image.revision="${IMAGE_REVISION}"

ENV IMAGE_REPOSITORY="${IMAGE_REPOSITORY}" \
    IMAGE_TAG="${IMAGE_TAG}" \
    IMAGE_REVISION="${IMAGE_REVISION}"

WORKDIR /app

RUN groupadd --system reals && useradd --system --gid reals reals

COPY --from=build /workspace/target/reals-backend-*.jar /app/app.jar

USER reals

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
