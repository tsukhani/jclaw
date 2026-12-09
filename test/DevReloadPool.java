import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.util.DriverDataSource;
import play.Play;
import play.db.DB;
import services.telemetry.TelemetryDataSource;

import javax.sql.DataSource;

import java.util.function.UnaryOperator;

/**
 * What a DEV restart leaves behind (JF-647, JF-648): Play keeps the pool and loads the application's classes anew, so
 * the datasource the pool draws its connections from is an instance of the class an older loader defined. This pool is
 * over the test database.
 */
final class DevReloadPool {

    private DevReloadPool() {}

    /** The caller closes it. */
    static HikariDataSource open(int maximumSize) throws Exception {
        return open(maximumSize, UnaryOperator.identity());
    }

    /** {@link #open(int)}, drawing from {@code around} the driver's datasource. */
    static HikariDataSource open(int maximumSize, UnaryOperator<DataSource> around) throws Exception {
        var live = DB.getDataSource().unwrap(HikariDataSource.class);
        var raw = around.apply(new DriverDataSource(live.getJdbcUrl(), live.getDriverClassName(),
                live.getDataSourceProperties(), live.getUsername(), live.getPassword()));
        var pool = new HikariDataSource();
        pool.setDataSource(anOlderLoadersTelemetryDataSource(raw, pool));
        pool.setMaximumPoolSize(maximumSize);
        pool.setConnectionTimeout(1_000);
        return pool;
    }

    private static DataSource anOlderLoadersTelemetryDataSource(DataSource raw, HikariDataSource pool) throws ReflectiveOperationException {
        var name = TelemetryDataSource.class.getName();
        var bytes = Play.classes.getApplicationClass(name).enhancedByteCode;
        var older = new ClassLoader(Play.classloader) {
            Class<?> define() {
                return defineClass(name, bytes, 0, bytes.length);
            }
        };
        var constructor = older.define().getDeclaredConstructor(DataSource.class, HikariDataSource.class);
        constructor.setAccessible(true);
        return (DataSource) constructor.newInstance(raw, pool);
    }
}
