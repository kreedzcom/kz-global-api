package kz.global.api.api

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kz.global.api.support.setupAdminRoutes
import kotlin.test.Test
import kotlin.test.assertEquals

class AdminAccessTest {
    @Test
    fun `every admin operation challenges missing and incorrect credentials`() = testApplication {
        setupAdminRoutes()
        val operations = mapOf(
            HttpMethod.Get to listOf("event-log", "maps/test/replay", "map-times", "players", "plugin-versions",
                "records", "records/00000000-0000-0000-0000-000000000001/replay", "servers", "servers/connected"),
            HttpMethod.Post to listOf("plugin-versions", "servers"),
            HttpMethod.Patch to listOf("players/STEAM_0:0:1/ban", "plugin-versions/1/cutoff",
                "records/00000000-0000-0000-0000-000000000001", "servers/1"),
            HttpMethod.Put to listOf("map-times/test"),
            HttpMethod.Delete to listOf("map-times/test", "records/00000000-0000-0000-0000-000000000001", "servers/1"),
        )

        for ((verb, paths) in operations) for (path in paths) for (token in listOf(null, "incorrect")) {
            val response = client.request("/admin/$path") {
                method = verb
                if (token != null) bearerAuth(token)
            }

            assertEquals(HttpStatusCode.Unauthorized, response.status, "$verb /admin/$path")
        }
    }
}
