package org.openjproxy.extension;

/**
 * A synchronous continuation valid only during the current interceptor call.
 * It may be invoked at most once, on the calling thread.
 */
@FunctionalInterface
public interface InterceptorChain {
    void proceed() throws Exception;
}
