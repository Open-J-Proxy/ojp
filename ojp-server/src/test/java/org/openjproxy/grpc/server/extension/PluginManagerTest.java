package org.openjproxy.grpc.server.extension;

import org.junit.jupiter.api.Test;
import org.openjproxy.extension.InterceptorChain;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.extension.RequestContext;
import org.openjproxy.extension.RequestInterceptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mock;

class PluginManagerTest {
    private static final class TestPlugin implements OjpPlugin, RequestInterceptor {
        private final String id;
        private final List<String> events;
        private int apiVersion = API_MAJOR_VERSION;
        private boolean failInitialization;
        private boolean failShutdown;

        private TestPlugin(String id, List<String> events) {
            this.id = id;
            this.events = events;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public String version() {
            return "1";
        }

        @Override
        public int apiMajorVersion() {
            return apiVersion;
        }

        @Override
        public void initialize(Map<String, String> configuration) {
            events.add("init:" + id + ":" + configuration.getOrDefault("value", ""));
            if (failInitialization) {
                throw new IllegalStateException("initialization failed");
            }
        }

        @Override
        public void shutdown() {
            events.add("close:" + id);
            if (failShutdown) {
                throw new IllegalStateException("shutdown failed");
            }
        }

        @Override
        public void intercept(RequestContext context, InterceptorChain chain) throws Exception {
            events.add("before:" + id);
            chain.proceed();
            events.add("after:" + id);
        }
    }

    private static PluginConfiguration config(String id, int order, Set<String> datasources) {
        return new PluginConfiguration(id, true, order, datasources, Map.of("value", id));
    }

    @Test
    void shouldInitializeAndInvokeInOrderForApplicableDatasourceAndCloseInReverse() throws Exception {
        List<String> events = new ArrayList<>();
        TestPlugin first = new TestPlugin("first", events);
        TestPlugin second = new TestPlugin("second", events);
        try (PluginManager manager = PluginManager.start(List.of(second, first),
                List.of(config("second", 20, Set.of("production")), config("first", 10, Set.of())))) {
            manager.executorFor("production").execute(mock(RequestContext.class), () -> events.add("execute"));
            assertEquals(List.of("init:first:first", "init:second:second", "before:first", "before:second",
                    "execute", "after:second", "after:first"), events);
            events.clear();
            manager.executorFor("other").execute(mock(RequestContext.class), () -> events.add("execute"));
            assertEquals(List.of("before:first", "execute", "after:first"), events);
            events.clear();
        }
        assertEquals(List.of("close:second", "close:first"), events);
    }

    @Test
    void shouldNotActivateDiscoveredPluginsWithoutConfiguration() throws Exception {
        List<String> events = new ArrayList<>();
        try (PluginManager manager = PluginManager.start(List.of(new TestPlugin("first", events)), List.of())) {
            assertTrue(manager.executorFor("anything").isEmpty());
            assertTrue(events.isEmpty());
        }
    }

    @Test
    void shouldValidateDuplicateMissingAndIncompatiblePluginsBeforeInitialization() {
        List<String> events = new ArrayList<>();
        TestPlugin plugin = new TestPlugin("first", events);
        assertThrows(IllegalArgumentException.class, () -> PluginManager.start(
                List.of(plugin, new TestPlugin("first", events)), List.of()));
        assertThrows(IllegalArgumentException.class, () -> PluginManager.start(List.of(plugin),
                List.of(config("missing", 0, Set.of()))));
        plugin.apiVersion = 2;
        assertThrows(IllegalArgumentException.class, () -> PluginManager.start(List.of(plugin),
                List.of(config("first", 0, Set.of()))));
        assertTrue(events.isEmpty());
    }

    @Test
    void shouldClosePartiallyInitializedPluginsInReverseOrder() {
        List<String> events = new ArrayList<>();
        TestPlugin first = new TestPlugin("first", events);
        TestPlugin second = new TestPlugin("second", events);
        second.failInitialization = true;
        assertThrows(IllegalStateException.class, () -> PluginManager.start(List.of(first, second),
                List.of(config("first", 1, Set.of()), config("second", 2, Set.of()))));
        assertEquals(List.of("init:first:first", "init:second:second", "close:second", "close:first"), events);
    }

    @Test
    void layoutFingerprintIsDeterministicAndExcludesPluginConfiguration() throws Exception {
        TestPlugin first = new TestPlugin("first", new ArrayList<>());
        TestPlugin second = new TestPlugin("second", new ArrayList<>());
        List<PluginConfiguration> configs = List.of(
                new PluginConfiguration("first", true, 1, Set.of("b", "a"), Map.of("secret", "one")),
                config("second", 2, Set.of()));
        try (PluginManager original = PluginManager.start(List.of(first, second), configs);
             PluginManager reordered = PluginManager.start(List.of(second, first), List.of(
                     config("second", 2, Set.of()),
                     new PluginConfiguration("first", true, 1, Set.of("a", "b"), Map.of("secret", "different"))));
             PluginManager different = PluginManager.start(List.of(first, second),
                     List.of(config("second", 1, Set.of()), config("first", 2, Set.of("a", "b"))))) {
            assertEquals(original.layoutFingerprint(), reordered.layoutFingerprint());
            assertNotEquals(original.layoutFingerprint(), different.layoutFingerprint());
        }
    }

    @Test
    void disablesOnlyExplicitlyOptionalPluginAfterInitializationFailure() throws Exception {
        List<String> events = new ArrayList<>();
        TestPlugin broken = new TestPlugin("broken", events);
        broken.failInitialization = true;
        TestPlugin healthy = new TestPlugin("healthy", events);
        try (PluginManager manager = PluginManager.start(List.of(broken, healthy), List.of(
                new PluginConfiguration("broken", true, 1, Set.of(), Map.of(), true),
                config("healthy", 2, Set.of())))) {
            manager.executorFor("any").execute(mock(RequestContext.class), () -> events.add("execute"));
            assertEquals(List.of("init:broken:", "close:broken", "init:healthy:healthy",
                    "before:healthy", "execute", "after:healthy"), events);
        }
        assertEquals("close:healthy", events.get(events.size() - 1));
    }

    @Test
    void failsStartupWhenDisabledPluginCannotCleanUpInitializationFailure() {
        TestPlugin broken = new TestPlugin("broken", new ArrayList<>());
        broken.failInitialization = true;
        broken.failShutdown = true;
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> PluginManager.start(
                List.of(broken), List.of(new PluginConfiguration("broken", true, 0, Set.of(), Map.of(), true))));
        assertEquals(1, failure.getSuppressed().length);
    }

    @Test
    void resolvesDatasourceOverridesAndRejectsUnsupportedPlugins() throws Exception {
        PluginConfiguration config = new PluginConfiguration("scoped", true, 0, Set.of(),
                Map.of("mode", "validate", "shared", "base"), false,
                Map.of("production", Map.of("mode", "optimize")));
        List<Map<String, Map<String, String>>> observed = new ArrayList<>();
        OjpPlugin scoped = new OjpPlugin() {
            public String id() { return "scoped"; }
            public String version() { return "1"; }
            public int apiMajorVersion() { return API_MAJOR_VERSION; }
            public void initialize(Map<String, String> values) { }
            public void initialize(Map<String, String> values, Map<String, Map<String, String>> overrides) {
                observed.add(overrides);
            }
            public void shutdown() { }
        };
        try (PluginManager ignored = PluginManager.start(List.of(scoped), List.of(config))) {
            assertEquals(Map.of("mode", "optimize", "shared", "base"), observed.get(0).get("production"));
            assertThrows(UnsupportedOperationException.class,
                    () -> observed.get(0).get("production").put("mode", "other"));
        }
        assertThrows(IllegalArgumentException.class,
                () -> PluginManager.start(List.of(new TestPlugin("scoped", new ArrayList<>())), List.of(config)));
    }
}
