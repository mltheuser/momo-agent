package codes.momo.agent.server.session

import codes.momo.agent.server.storage.SelectionPatch
import codes.momo.agent.server.storage.SessionStore
import codes.momo.agent.server.storage.rename
import codes.momo.agent.server.storage.select
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal suspend fun SessionRegistry.rename(id: String, title: String): SessionSummary =
    changeMetadata(id) { rename(id, title) }

internal suspend fun SessionRegistry.select(id: String, patch: SelectionPatch): SessionSummary =
    changeMetadata(id) { select(id, patch) }

// Under the tree's lock, as a run's start is: each change reads the metadata it replaces.
private suspend fun SessionRegistry.changeMetadata(id: String, change: SessionStore.() -> Unit): SessionSummary {
    val tree = treeOf(id)
    changes.announcing {
        tree.root.mutex.withLock {
            withContext(Dispatchers.IO) { store.change() }
        }
    }
    return summary(id)
}
