package org.openjproxy.extension;

/**
 * Explicitly rejects a request before the continuation is invoked.
 */
public class RequestRejectedException extends Exception {
    public RequestRejectedException(String message) {
        super(message);
    }
}
