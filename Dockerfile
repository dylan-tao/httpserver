# ---- build stage: compile and package the library on JDK 25 ----
FROM maven:3.10-eclipse-temurin-25-noble AS build
WORKDIR /src
COPY pom.xml .
COPY src ./src
# sources/javadoc jars are skipped so the artifact glob below matches exactly
# one file; tests run in CI (.github/workflows/ci.yml), not in the image build
RUN mvn -B -ntp -DskipTests -Dmaven.source.skip=true -Dmaven.javadoc.skip=true package

# ---- runtime stage: the demo file server on a JRE ----
FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=build /src/target/httpserver-*.jar httpserver.jar
# the demo mains (SimpleFileServer, FileServerHandler, ...) are test sources
COPY --from=build /src/target/test-classes ./test-classes
RUN mkdir -p /app/fileserver
EXPOSE 8080
# demo endpoints: /files (static content), /echo, /devnull, / (hello world)
CMD ["java", "-XX:+UseCompactObjectHeaders", "-XX:MaxRAMPercentage=50", "-XX:+UseG1GC", "-XX:G1PeriodicGCInterval=30000", "-Drobaho.net.httpserver.maxConnections=4096", "-Drobaho.net.httpserver.maxIdleConnections=100", "-Drobaho.net.httpserver.idleInterval=15", "-Drobaho.net.httpserver.clockTick=5000", "-Drobaho.net.httpserver.maxReqTime=60", "-Drobaho.net.httpserver.http2PingIntervalMillis=10000", "-Drobaho.net.httpserver.maxRequestBodySize=1048576", "-Drobaho.net.httpserver.max_form_bytes=1048576", "-Drobaho.net.httpserver.max_form_params=200", "-Drobaho.net.httpserver.max_multipart_field_bytes=262144", "-Drobaho.net.httpserver.bufferSize=16384", "-Drobaho.net.httpserver.http2MaxConcurrentStreams=100", "-Drobaho.net.httpserver.http2InitialWindowSize=65535", "-Drobaho.net.httpserver.http2ConnectionWindowSize=65535", "-Drobaho.net.httpserver.http2AutoTuneMaxWindow=524288", "-cp", "httpserver.jar:test-classes", "SimpleFileServer", "fileserver", "8080", "fileserver/logfile.txt"]
