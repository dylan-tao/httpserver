module com.beeico.httpserver {
    requires java.management;
    exports com.beeico.httpserver.api;
    exports com.beeico.httpserver.extras;
    exports com.beeico.httpserver.websockets;
    exports com.beeico.httpserver.http2;
}
