FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -B -q dependency:go-offline
COPY src src
RUN ./mvnw -B -q package -DskipTests

FROM eclipse-temurin:21-jre
COPY --from=build /src/target/mate-ledger-core-*.jar /app.jar
USER 10001
ENTRYPOINT ["java", "-jar", "/app.jar"]
