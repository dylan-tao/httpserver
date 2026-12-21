# beeico-bixi-server (com.beeico.bixi)

This file is a short summary. The Chinese README is the complete reference.

A zero-dependency HTTP server with its own API, designed for virtual threads.
Includes HTTP/1.1, HTTP/2 (ALPN + h2c prior-knowledge) and WebSocket support.
Develop with JDK 25, run on JRE 25; no `jdk.httpserver` module or JDK SPI is
required.

- JDK 25 build / JRE 25 runtime, zero runtime dependencies, virtual-thread-per-connection
- HTTP/2: ALPN over TLS, h2c prior knowledge, flow control, HPACK
- WebSocket: handler API, buffered variant with bounded queues
- extras: form/urlencoded/multipart parsing, reverse proxy

See [README.md](README.md) for the full Chinese documentation
(configuration table, benchmark results, tuning guide) and
[MIGRATION.md](MIGRATION.md) for the 5.0 configuration and API contract:
the naming rule with no alias table, the value grammar, and the removed
process-wide accessors.

## Quick start

The core jar is a library: it has no `main` method and no `Main-Class`.
The embedding application owns `main`, configuration and lifecycle. Use
`ServerBuilder` to configure and bind a server:

```java
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerRuntime;

ServerRuntime server = ServerBuilder.http()
    .host("0.0.0.0")
    .port(8080)
    .context("/", exchange -> {
        byte[] body = "hello".getBytes();
        exchange.sendResponseHeaders(200, body.length);
        try (var os = exchange.getResponseBody()) { os.write(body); }
    })
    .build();

server.start();
// ... application lifetime ...
server.stop(java.time.Duration.ofSeconds(2));
server.awaitTermination();
```

`ServerRuntime` exposes `start()`, `stop()`, `stop(Duration)`,
`awaitTermination()`, `isRunning()` and `address()`. `ServerBuilder` is the only
creation entry point; middleware is registered with `middleware(path, filter)`.
Requires JRE 25 at runtime; no JDK provider property and no `--add-opens` are
needed.

Run `bash src/test/jre25/verify-jre25.sh` with a JDK 25 `JAVA_HOME` to build a
minimal `jlink` image (`java.base` plus the one `java.management` read) and smoke
test the library on a pure JRE25 runtime.
