package example.facepal.dashboardbff

import org.flywaydb.core.Flyway
import java.io.File
import java.util.Properties

/**
 * The migration job (ADR-0031, ADR-0032): an Argo CD pre-sync hook runs the BFF's image with
 * FACEPAL_MIGRATE_ONLY=true. It logs in with the owner login from Vault
 * (`database/creds/dashboard-bff-<tenant>-migrate`), applies db/migration and exits, without
 * starting the web server or needing any other secret. The pods then run with Flyway off and
 * the app login only.
 */
object Migrate {
    private val ROLE = Regex("^[a-z][a-z0-9_]{0,62}$")

    /** Applies every pending migration; returns how many ran. */
    fun run(url: String, user: String, password: String, appRole: String): Int {
        require(ROLE.matches(appRole)) { "DB_APP_ROLE must be a plain role name" }
        return Flyway.configure()
            .dataSource(url, user, password)
            .locations("classpath:db/migration")
            .placeholders(mapOf("app_role" to appRole))
            .load()
            .migrate()
            .migrationsExecuted
    }

    /** From the environment and the Vault agent's file (`db.username`, `db.password`). */
    fun fromEnvironment(env: Map<String, String>): Int {
        val creds = Properties()
        File(env["DB_CREDENTIALS_FILE"] ?: "/vault/secrets/db").takeIf { it.isFile }?.reader()?.use { creds.load(it) }
        val user = creds.getProperty("db.username") ?: env["DB_USERNAME"] ?: error("no database user")
        val password = creds.getProperty("db.password") ?: env["DB_PASSWORD"] ?: ""
        return run(env["DB_URL"] ?: error("DB_URL is required"), user, password, env["DB_APP_ROLE"] ?: "dashboard_bff_app")
    }
}
