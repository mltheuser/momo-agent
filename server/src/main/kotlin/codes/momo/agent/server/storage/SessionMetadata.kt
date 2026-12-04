package codes.momo.agent.server.storage

import ai.router.sdk.chat.ReasoningEffort
import codes.momo.agent.RunSettings
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText

/** What a session is set to, kept beside the log of what happened in it: no rewind changes it. */
@Serializable
internal data class SessionMetadata(val title: String, val selection: SessionSelection)

internal fun SessionStore.readMetadata(id: String): SessionMetadata =
    reading(id) { Json.decodeFromString(metadataFile(id).readText()) }

internal fun SessionStore.writeMetadata(id: String, metadata: SessionMetadata) {
    val file = metadataFile(id)
    file.parent.createDirectories()
    replaceAtomically(file, Json.encodeToString(metadata))
}

internal fun SessionStore.rename(id: String, title: String) {
    writeMetadata(id, readMetadata(id).copy(title = title))
}

internal fun SessionStore.select(id: String, patch: SelectionPatch) {
    val metadata = readMetadata(id)
    writeMetadata(id, metadata.copy(selection = metadata.selection.mergedWith(patch)))
}

private fun SessionStore.metadataFile(id: String): Path = logFile(id).resolveSibling("session.json")

@Serializable
internal data class ChatSelection(val model: String, val reasoningEffort: ReasoningEffort)

/** What a session's next prompt runs with, as far as chosen: a null [chat] is unset, a missing tool entry too. */
@Serializable
internal data class SessionSelection(val chat: ChatSelection?, val toolModels: Map<String, String>) {

    fun mergedWith(patch: SelectionPatch): SessionSelection =
        SessionSelection(patch.chat ?: chat, toolModels + patch.toolModels)

    /** The selection as a run's settings; null while [chat] is unset. */
    fun runSettings(): RunSettings? = chat?.let { RunSettings(it.model, it.reasoningEffort, toolModels) }

    companion object {

        val NONE: SessionSelection = SessionSelection(chat = null, toolModels = emptyMap())

        fun startingWith(settings: RunSettings?): SessionSelection =
            settings?.let { NONE.mergedWith(SelectionPatch.of(it)) } ?: NONE
    }
}

/** A change to a [SessionSelection]: an absent [chat] or tool entry leaves that slot as it is. */
@Serializable
internal data class SelectionPatch(
    val chat: ChatSelection? = null,
    val toolModels: Map<String, String> = emptyMap(),
) {

    val isEmpty: Boolean
        get() = chat == null && toolModels.isEmpty()

    companion object {

        fun of(settings: RunSettings): SelectionPatch =
            SelectionPatch(ChatSelection(settings.model, settings.reasoningEffort), settings.toolModels)
    }
}
