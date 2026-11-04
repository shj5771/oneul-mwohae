package com.oneulmwohae.source.myrealtrip;

import java.time.Duration;

public class RateLimitedException extends McpException {

    private final Duration retryAfter;

    public RateLimitedException(Duration retryAfter) {
        super("호출 제한 (retryAfter " + retryAfter.toSeconds() + "s)");
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
