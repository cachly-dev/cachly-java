package dev.cachly;

/**
 * Exception thrown by the cachly Java SDK.
 */
public final class CachlyException extends RuntimeException {
    public CachlyException(String message, Throwable cause) {
        super(message, cause);
    }

    public CachlyException(String message) {
        super(message);
    }
}

