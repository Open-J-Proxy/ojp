package org.openjproxy.datasource;

/**
 * Describes missing classes without assuming that every missing dependency is a JDK module.
 */
public final class DependencyDiagnostics {
    private DependencyDiagnostics() {
    }

    public static String describe(Throwable failure) {
        Throwable cause = failure;
        while (cause != null) {
            if (cause instanceof ClassNotFoundException || cause instanceof NoClassDefFoundError) {
                String name = cause.getMessage();
                if (name != null) {
                    String normalized = name.replace('/', '.');
                    if (normalized.startsWith("java.") || normalized.startsWith("jdk.")
                            || normalized.startsWith("com.sun.net.httpserver.")) {
                        return "Missing class " + name + " may belong to a Java runtime module. "
                                + "Check the module with jdeps and try the Full image.";
                    }
                    return "Missing class " + name + ". Check the external library's JAR dependencies; "
                            + "if it belongs to a Java runtime module, try the Full image.";
                }
            }
            cause = cause.getCause();
        }
        return "Inspect the original exception and check the implementation's dependencies.";
    }
}
