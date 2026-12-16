package io.javahook;

import io.javahook.db.Database;
import io.javahook.db.MigrationRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Main {
    private static final Logger log = LoggerFactory.getLogger(Main.class);

    public static void main(String[] args) {
        Config config = Config.fromEnv();
        Database database = new Database(config);
        App app = new App(config, database);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("shutting down javahook...");
            try {
                app.close();
            } finally {
                database.close();
            }
        }, "javahook-shutdown"));

        new MigrationRunner(database).migrate();
        app.start();
    }
}
