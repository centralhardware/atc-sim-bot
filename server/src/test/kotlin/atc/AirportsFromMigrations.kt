package atc

import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtensionContext

/** Every test class sees the airports a migrated database holds, read from the airport data migrations (registered for all tests in META-INF/services). */
class AirportsFromMigrations : BeforeAllCallback {
    override fun beforeAll(context: ExtensionContext) {
        if (Airports.files.isEmpty()) Airports.use(AirportData.fromMigrations())
    }
}
