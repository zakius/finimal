package com.zakius.finimal.desktop

import finimal.core.catching
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The Jellyfin SDK finds the serializers of request and reply types by reflection. In the Linux native image that fails
 * for a type tools/native-image/config lacks, at run time and only there: "Mark played" never reached the server.
 */
class NativeImageConfigTest {
    @Test fun theConfigHasEveryTypeTheAppExchangesWithTheServer() {
        val needed = sdkCalls().flatMap { (api, name) -> modelTypes(api, name) }.toSortedSet()
        assertTrue("org.jellyfin.sdk.model.api.UpdateUserItemDataDto" in needed, "found the request type of updateItemUserData")
        assertTrue("org.jellyfin.sdk.model.api.UserItemDataDto" in needed, "found its reply type")

        val config = File("../tools/native-image/config/reachability-metadata.json").readText()
        val entries = Json.parseToJsonElement(config).jsonObject.getValue("reflection").jsonArray.map { it.jsonObject }
        val missing = needed.filterNot { type ->
            entries.any { it.has(type, "fields", "Companion") } && entries.any { it.has("$type\$Companion", "methods", "serializer") }
        }
        assertEquals(emptyList(), missing, "add these to tools/native-image/config/reachability-metadata.json, as for BaseItemDto")
    }

    private fun JsonObject.has(type: String, members: String, name: String): Boolean {
        if (get("type") != JsonPrimitive(type)) return false
        return get(members)?.jsonArray.orEmpty().any { it.jsonObject["name"]?.jsonPrimitive?.content == name }
    }

    /** Every `xxxApi.call(` in the desktop app's sources, as the SDK's class and the method name. */
    private fun sdkCalls(): Set<Pair<Class<*>, String>> {
        val calls = mutableSetOf<Pair<Class<*>, String>>()
        val sources = listOf("../shared/src/commonMain", "../shared/src/desktopMain", "src/main").flatMap { dir ->
            File(dir).walk().filter { it.extension == "kt" }
        }
        for (file in sources) {
            val code = file.readLines().filterNot { it.startsWith("import ") }.joinToString("\n")
            for (match in Regex("""\.(\w+Api)\b(?:\s*\.\s*(\w+)\s*\()?""").findAll(code)) {
                val (property, method) = match.destructured
                val className = "org.jellyfin.sdk.api.operations." + property.replaceFirstChar { it.uppercase() }
                val api = catching { Class.forName(className) }.getOrNull() ?: continue // Such as createApi().
                assertTrue(method.isNotEmpty(), "${file.name}: call $property's method on it directly, so this test can see which")
                calls += api to method
            }
        }
        return calls
    }

    /** The request and reply types in the signature. The reply is the type argument of the suspend function's continuation. */
    private fun modelTypes(api: Class<*>, method: String): List<String> {
        val signatures = api.methods.filter { it.name == method }.flatMap { it.genericParameterTypes.toList() }
        assertTrue(signatures.isNotEmpty(), "${api.simpleName}.$method exists")
        return signatures
            .flatMap { Regex("""org\.jellyfin\.sdk\.model\.api\.\w+""").findAll(it.typeName) }
            .map { it.value }
            .filterNot { it.endsWith(".request") || Class.forName(it).isEnum } // Enums go in the URL by name.
    }
}
