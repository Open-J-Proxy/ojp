package imagevarianttest;

import java.util.Map;
import javax.sql.DataSource;
import jdk.jshell.JShell;
import org.openjproxy.datasource.ConnectionPoolProvider;
import org.openjproxy.datasource.PoolConfig;

public class ModuleProvider implements ConnectionPoolProvider {
    public String id() {
        return "module-test";
    }

    public boolean isAvailable() {
        try (JShell shell = JShell.create()) {
            return !shell.eval("1 + 1").isEmpty();
        }
    }

    public DataSource createDataSource(PoolConfig config) {
        throw new UnsupportedOperationException();
    }

    public void closeDataSource(DataSource dataSource) {
    }

    public Map<String, Object> getStatistics(DataSource dataSource) {
        return Map.of();
    }
}
