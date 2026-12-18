package imagevarianttest;

import org.openjproxy.datasource.ConnectionPoolProviderRegistry;
import org.openjproxy.grpc.server.utils.DriverLoader;

public class ProviderProbe {
    public static void main(String[] args) {
        if (!DriverLoader.loadDriversFromPath("/test-libs")) {
            throw new IllegalStateException("External library loading failed");
        }
        if (ConnectionPoolProviderRegistry.getProvider("module-test").isEmpty()) {
            throw new IllegalStateException("Test provider not discovered");
        }
        System.out.println("External module provider executed");
    }
}
