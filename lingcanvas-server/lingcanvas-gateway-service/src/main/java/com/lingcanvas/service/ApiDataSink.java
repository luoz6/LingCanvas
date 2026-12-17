package com.lingcanvas.service;

/** Optional access statistics. V0 has no statistics backend. */
@FunctionalInterface
public interface ApiDataSink {
    void sendMessage(String message);
}
