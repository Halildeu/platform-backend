FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY . .
RUN mvn -q -pl site-ops-service -am -DskipTests package

# Same pinned runtime as budget-service: BellSoft Liberica alpine-musl JRE at an
# exact release, never a floating tag. See budget-service/Dockerfile for why.
FROM bellsoft/liberica-openjre-alpine-musl:21.0.12-10
RUN addgroup -S app && adduser -S -G app -u 10001 app
WORKDIR /app
COPY --from=build /workspace/site-ops-service/target/site-ops-service-*.jar app.jar
USER 10001:10001
EXPOSE 8102
ENTRYPOINT ["java","-XX:MaxRAMPercentage=75.0","-jar","/app/app.jar"]
