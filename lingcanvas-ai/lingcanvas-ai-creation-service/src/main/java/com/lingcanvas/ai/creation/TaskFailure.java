package com.lingcanvas.ai.creation;

enum TaskFailure {
    QUEUE_TIMEOUT,
    PROVIDER_REJECTED,
    PROVIDER_FAILED,
    PROVIDER_CANCELLED,
    GENERATION_FAILED,
    DELIVERY_FAILED,
    VERIFICATION_TIMEOUT,
    UNKNOWN_FAILURE;

    static TaskFailure forTask(String status, String storedCode) {
        if (!"FAILED".equals(status)) return null;
        for (var reason : values()) {
            if (reason.name().equals(storedCode)) return reason;
        }
        return UNKNOWN_FAILURE;
    }
}
