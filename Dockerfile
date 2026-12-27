FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
ENV MAVEN_OPTS="-Xmx384m -XX:ActiveProcessorCount=2"
COPY api-gateway api-gateway
COPY inventory-service inventory-service
COPY catalog-service catalog-service
COPY checkout-service checkout-service
COPY notification-worker notification-worker
RUN mkdir /jars && for svc in inventory-service checkout-service catalog-service notification-worker api-gateway; do mvn -B -ntp -f "$svc/pom.xml" -Dmaven.test.skip=true package && cp "$svc"/target/*.jar /jars/"$svc.jar" || exit 1; done

FROM apache/kafka:4.2.2 AS broker
FROM eclipse-temurin:21-jre-jammy AS java
FROM postgres:17-bookworm
RUN apt-get update && apt-get install -y --no-install-recommends redis-server python3-yaml python3-psycopg2 procps && rm -rf /var/lib/apt/lists/*
COPY --from=java /opt/java/openjdk /opt/java/openjdk
ENV JAVA_HOME=/opt/java/openjdk PATH="/opt/java/openjdk/bin:${PATH}" LOG_DIR=/tmp/kafka-log
COPY --from=broker /opt/kafka /opt/kafka
RUN chmod -R a+rX /opt/kafka
COPY --from=build /jars /app
WORKDIR /app
COPY deployment/compose.check.yaml deployment/check-databases.sql deployment/trial.py ./
ENTRYPOINT ["bash","-ec","mkdir -p /data && chown postgres:postgres /data && exec gosu postgres python3 -u trial.py"]
