/*
 * Zero-dependency HTTP/1.1, HTTP/2 and AbstractWebSocket server library.
 */
module com.beeico.bixi {
    requires java.management;
    exports com.beeico.bixi.api;
    exports com.beeico.bixi.extras;
    exports com.beeico.bixi.websockets;
    exports com.beeico.bixi.http2;
}
