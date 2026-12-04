FROM eclipse-temurin:21.0.11_10-jdk-jammy@sha256:dbfd085220ae632a0830166e443747d1ee89e9038d92e3b48c3e5e9d8292b9a7 AS build
WORKDIR /build
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY inventory-service/pom.xml inventory-service/pom.xml
COPY inventory-service/src inventory-service/src
RUN sh mvnw --batch-mode package

FROM eclipse-temurin:21.0.11_10-jre-jammy@sha256:8208b3a3733529f42c4b565bfcbf16d914eb628f3ead8488b6b4d6363fcbe7cf
WORKDIR /app
RUN command -v bash && groupadd --gid 10001 sahaaya && useradd --uid 10001 --gid 10001 --no-create-home sahaaya
COPY --from=build /build/inventory-service/target/inventory-service.jar app.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
