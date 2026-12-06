FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY . .
# services.gradle.org и Maven Central иногда отдают 429 с IP GitHub-раннеров.
# Ретраи внутри одного RUN: уже скачанное к моменту сбоя сохраняется для повтора.
RUN ./gradlew :app:bootJar --no-daemon -x test || \
    (sleep 30 && ./gradlew :app:bootJar --no-daemon -x test) || \
    (sleep 90 && ./gradlew :app:bootJar --no-daemon -x test)

FROM eclipse-temurin:21-jre AS runtime
WORKDIR /opt/advisor
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]

FROM runtime AS prebuilt
COPY app.jar app.jar

FROM runtime
COPY --from=build /src/app/build/libs/*.jar app.jar
