FROM maven:3.9-eclipse-temurin-17 AS builder

WORKDIR /build

COPY connector-build/pom.xml .
COPY connector-build/src ./src

RUN mvn dependency:resolve
RUN mvn package -DskipTests

FROM confluentinc/cp-kafka-connect:7.7.8

RUN mkdir -p /usr/share/confluent-hub-components/iceberg-kafka-connect
COPY --from=builder /build/target/dependency/*.jar \
    /usr/share/confluent-hub-components/iceberg-kafka-connect/

COPY --from=builder /build/target/iceberg-kafka-connect-plugin-1.10.1.jar \
    /usr/share/confluent-hub-components/iceberg-kafka-connect/
