# Temurin 17.0.21.1+2, Ubuntu 24.04. This digest includes curl, tzdata, CA certificates and DejaVu Sans.
FROM eclipse-temurin:17-jre-noble@sha256:f2b15432f31be6b7390485a0a632e803b29dbe138c0fb27268f1eac220e41b1f
RUN groupadd -g 10001 lingcanvas \
    && useradd -u 10001 -g 10001 -M -s /usr/sbin/nologin lingcanvas \
    && install -d -o 10001 -g 10001 /wan-receipts
ARG APP_JAR=app.jar
COPY ${APP_JAR} /app.jar
COPY console-log4j2.xml /opt/lingcanvas/console-log4j2.xml
USER 10001:10001
ENTRYPOINT ["java", "-Djava.awt.headless=true", "-Duser.timezone=UTC", "-Duser.home=/tmp"]
CMD ["-XX:ActiveProcessorCount=2", "-Xms64m", "-Xmx384m", "-jar", "/app.jar"]
