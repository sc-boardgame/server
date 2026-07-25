package scboardgame.server.persistence;

/**
 * Migrate-and-exit entry point: opens the pool (which runs Flyway per {@code SCBG_DB_MIGRATE}),
 * closes it, and returns. Nothing is served, no game is provisioned, no port is bound.
 *
 * <h2>Why this exists as a second {@code main}</h2>
 *
 * The games database has one schema shared by every game server, and game containers therefore run
 * Flyway {@code validate}, never {@code migrate} — a migration attached to a game release would be
 * a race between however many games happen to start at once, and games start constantly and
 * concurrently by design ({@code manager/docs/implementation/contracts.md} §1.1).
 *
 * <p>That leaves the schema unowned, and the first game against an empty database failing {@code
 * validate} at startup. This class is the owner: run once per database, from {@code
 * deploy/db-init/job.yaml}, before any game exists.
 *
 * <p>It cannot be {@link scboardgame.server.ServerMain} with a flag, because {@code ServerMain}
 * starts Javalin and blocks forever — a Kubernetes {@code Job} whose container never exits never
 * completes, so it would hang rather than migrate. Running the ordinary server "just for its
 * migration side effect" is exactly the mistake this class prevents.
 *
 * <p>Invoked directly off the installed classpath, since the {@code application} plugin's start
 * script hardcodes {@code ServerMain}:
 *
 * <pre>
 * java -cp '/opt/scboardgame/lib/*' scboardgame.server.persistence.SchemaMigrator
 * </pre>
 */
public final class SchemaMigrator {

    private SchemaMigrator() {
    }

    /**
     * Exits {@code 0} on success and {@code 1} on failure, with the reason on stderr — a {@code
     * Job} reads the exit code, so a migration that failed must never look like one that worked.
     */
    public static void main(String[] args) {
        PersistenceConfig config = PersistenceConfig.fromEnvironment();

        if (config.mode() != PersistenceConfig.Mode.POSTGRES) {
            System.err.println("refusing to run: SCBG_PERSISTENCE must be 'postgres' (was " + config.mode()
                    + "). There is no schema to migrate in any other mode.");
            System.exit(1);
        }
        if (!config.migrate()) {
            // Failing here rather than silently validating is the point: this program exists only
            // to migrate, so being asked not to is a configuration error, and a green Job that
            // quietly did nothing would leave the next game failing `validate` with no clue why.
            System.err.println("refusing to run: SCBG_DB_MIGRATE must be 'true'. This entry point "
                    + "exists to migrate the schema; game containers validate instead.");
            System.exit(1);
        }

        System.out.println("migrating schema: " + config);
        try (Database ignored = Database.open(config)) {
            System.out.println("schema migration complete");
        } catch (RuntimeException e) {
            System.err.println("schema migration FAILED: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }
}
