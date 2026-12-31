FROM eclipse-temurin:17-jdk AS build
WORKDIR /app

# Download dependencies first so they stay cached
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -ntp dependency:go-offline

# Tests already run in CI
COPY src ./src
RUN ./mvnw -B -ntp -DskipTests clean package

FROM eclipse-temurin:17-jre
WORKDIR /app

# Don't run as root
RUN useradd -r -u 1001 appuser
COPY --from=build /app/target/*.jar app.jar
RUN mkdir -p /app/data/uploads && chown -R appuser:appuser /app
USER appuser

EXPOSE 8080

# The server only has 1 GB of memory
ENV JAVA_OPTS="-XX:MaxRAMPercentage=60 -XX:InitialRAMPercentage=40"
ENV SPRING_PROFILES_ACTIVE=prod

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
  CMD wget -qO- http://localhost:8080/actuator/health | grep -q '"status":"UP"' || exit 1

ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar app.jar"]
