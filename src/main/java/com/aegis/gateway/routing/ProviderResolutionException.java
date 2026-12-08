package com.aegis.gateway.routing;

import org.springframework.http.HttpStatus;

/**
 * Exception thrown when provider or model resolution fails (e.g. unknown provider or disallowed model).
 */
public class ProviderResolutionException extends RuntimeException {

    private final HttpStatus status;

    public ProviderResolutionException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
