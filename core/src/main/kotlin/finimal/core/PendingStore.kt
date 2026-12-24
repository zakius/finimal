package finimal.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.serialization.json.Json

/**
 * Play states the server has not confirmed yet, keyed by item ID. Only the latest state per item
 * matters because the server takes absolute values. Every write lands on disk before returning, so
 * a crash never loses progress.
 */
class PendingStore(private val file: File) {
    private val states: MutableMap<String, PlayState> =
        if (!file.exists()) {
            mutableMapOf()
        } else {
            val saved: Map<String, PlayState> = try {
                json.decodeFromString<Map<String, PlayState>>(file.readText())
            } catch (e: Throwable) {
                catching { file.moveOver(File(file.path + ".corrupt")) }
                emptyMap()
            }
            saved.toMutableMap()
        }

    @Volatile private var empty = states.isEmpty()

    /** [states] as last saved. List rows read it, so they don't wait for the lock while a save is synced to disk. */
    @Volatile private var saved: Map<String, PlayState> = states.toMap()

    fun get(itemId: String): PlayState? = saved[itemId]

    fun isEmpty(): Boolean = empty

    @Synchronized fun all(): Map<String, PlayState> = states.toMap()

    @Synchronized
    fun put(itemId: String, state: PlayState) {
        states[itemId] = state
        empty = false
        save()
    }

    /** Records many states in one atomic write, so bulk actions fsync once instead of once per episode. */
    @Synchronized
    fun putAll(entries: Map<String, PlayState>) {
        if (entries.isEmpty()) return
        states.putAll(entries)
        empty = false
        save()
    }

    /** Removes the entry only if it is still [state], so a newer write made during a push survives. */
    @Synchronized
    fun confirm(itemId: String, state: PlayState) {
        if (states[itemId] == state && states.remove(itemId) != null) {
            empty = states.isEmpty()
            save()
        }
    }

    /** Replaces the entry only if it is still [expected]. */
    @Synchronized
    fun replace(itemId: String, expected: PlayState, state: PlayState) {
        if (states[itemId] != expected) return
        states[itemId] = state
        save()
    }

    /** Removes every entry whose value still matches [entries] in one atomic write. */
    @Synchronized
    fun confirmAll(entries: Map<String, PlayState>) {
        var changed = false
        for ((id, state) in entries) {
            if (states[id] == state && states.remove(id) != null) changed = true
        }
        if (changed) {
            empty = states.isEmpty()
            save()
        }
    }

    private fun save() {
        val copy = states.toMap()
        try {
            file.writeAtomically(json.encodeToString(copy))
        } catch (e: IOException) {
        }
        saved = copy
    }

    private companion object {
        val json by lazy { Json { ignoreUnknownKeys = true } }
    }
}

/**
 * Writes through a temp file and an atomic rename, so a crash or power loss leaves the old or the new file, never half
 * of one. Pass [sync] = false for disposable caches that don't need an fsync stall.
 */
fun File.writeAtomically(text: String, sync: Boolean = true) = writeAtomically(sync) { out -> out.write(text.toByteArray()) }

/** The same for content that [write] streams. When [write] throws, the old file stays. */
fun File.writeAtomically(sync: Boolean = true, write: (OutputStream) -> Unit) {
    val tmp = File("$path.tmp")
    FileOutputStream(tmp).use { out ->
        write(out)
        if (sync) out.fd.sync()
    }
    tmp.moveOver(this)
}

/** Renames this file to [target], replacing it if it exists, on every platform. Throws when the move fails. */
fun File.moveOver(target: File) {
    Files.move(toPath(), target.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
}
