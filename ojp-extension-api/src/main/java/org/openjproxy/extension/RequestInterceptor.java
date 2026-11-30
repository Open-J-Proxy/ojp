package org.openjproxy.extension;

/**
 * Synchronous, thread-safe request interception.
 * Implementations must either continue once or throw {@link RequestRejectedException}.
 */
@FunctionalInterface
public interface RequestInterceptor {
    void intercept(RequestContext context, InterceptorChain chain) throws Exception;
}
