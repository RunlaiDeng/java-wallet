FROM eclipse-temurin:21-jdk AS builder
WORKDIR /wallet
COPY gradlew settings.gradle build.gradle gradle.properties ./
COPY gradle ./gradle
COPY src ./src
RUN ./gradlew --no-daemon bootJar && cp build/libs/java-wallet-*.jar /tmp/wallet.jar

FROM eclipse-temurin:21-jre
WORKDIR /wallet
COPY --from=builder /tmp/wallet.jar ./wallet.jar
USER 10001:10001
ENV SERVER_ADDRESS=0.0.0.0 SERVER_PORT=8080
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/wallet/wallet.jar"]
