FROM maven:3.9-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320 AS build
WORKDIR /app
COPY pom.xml .
COPY src/main src/main
RUN --mount=type=cache,id=tw-test-maven,target=/cache,sharing=locked \
    mvn -B -ntp -Dmaven.repo.local=/cache -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
RUN apk add --no-cache --upgrade \
    busybox=1.37.0-r34 busybox-binsh=1.37.0-r34 ssl_client=1.37.0-r34 zlib=1.4-r0 \
    openssl=3.5.10-r0 libcrypto3=3.5.10-r0 libssl3=3.5.10-r0 libexpat=2.11.0-r0 sqlite-libs=3.54.1-r1
WORKDIR /app
COPY --from=build /app/target/api-*.jar api.jar
USER 10001
ENTRYPOINT ["java", "-jar", "/app/api.jar"]
