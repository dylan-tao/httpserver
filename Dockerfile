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
COPY --from=build /src/target/beeico-bixi-server-*.jar bixi-server.jar
# the demo mains (SimpleFileServer, FileServerHandler, ...) are test sources
COPY --from=build /src/target/test-classes ./test-classes
RUN mkdir -p /app/fileserver
EXPOSE 8080
# demo endpoints: /files (static content), /echo, /devnull, / (hello world)
# every -D names a registered key and carries the unit its kind requires; the key table is in README.md
CMD ["java", "-XX:+UseCompactObjectHeaders", "-XX:MaxRAMPercentage=50", "-XX:+UseG1GC", "-XX:G1PeriodicGCInterval=30000", \
    "-Dbeeico.bixi.connection.maxCount=4096", \
    "-Dbeeico.bixi.connection.maxIdleCount=100", "-Dbeeico.bixi.connection.idleDuration=15s", \
    "-Dbeeico.bixi.connection.cleanerInterval=5s", "-Dbeeico.bixi.connection.bufferSize=16kb", \
    "-Dbeeico.bixi.request.timeout=60s", "-Dbeeico.bixi.request.maxBodySize=1mb", \
    "-Dbeeico.bixi.form.maxSize=1mb", "-Dbeeico.bixi.form.maxParamCount=200", \
    "-Dbeeico.bixi.form.maxMultipartFieldSize=256kb", "-Dbeeico.bixi.http2.pingInterval=10s", \
    "-Dbeeico.bixi.http2.maxConcurrentStreamCount=100", "-Dbeeico.bixi.http2.initialWindowSize=65535b", \
    "-Dbeeico.bixi.http2.connectionWindowSize=65535b", "-Dbeeico.bixi.http2.autoTuneMaxWindowSize=512kb", \
    "-cp", "bixi-server.jar:test-classes", "SimpleFileServer", "fileserver", "8080", "fileserver/logfile.txt"]
