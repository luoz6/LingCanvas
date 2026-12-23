package com.lingcanvas.ai.creation;

final class ImagePayload {
    static final int MAX_BYTES = 10 * 1024 * 1024;

    private ImagePayload() {}

    static void checkSize(long bytes) {
        if (bytes < 1 || bytes > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid PNG length");
        }
    }
}
