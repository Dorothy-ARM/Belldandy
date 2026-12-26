package moe.antimony.hoshi.features.english.backup

import androidx.annotation.MainThread
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Drive alone sees a frozen process lifecycle while a validated library is being installed. */
@Singleton
internal class BackupSyncLifecycleGate internal constructor(
    registry: (LifecycleOwner) -> LifecycleRegistry,
) : LifecycleOwner {
    @Inject constructor() : this({ LifecycleRegistry(it) })

    override val lifecycle = registry(this)
    private val restoring = MutableStateFlow(false)
    val isRestoringBooks = restoring.asStateFlow()
    private var process: Lifecycle? = null

    @MainThread
    fun attach(source: Lifecycle) {
        check(process == null)
        process = source
        source.addObserver(LifecycleEventObserver { _, event ->
            if (!restoring.value) lifecycle.handleLifecycleEvent(event)
        })
    }

    @MainThread
    fun enterBooksRestore() {
        restoring.value = true
    }

    @MainThread
    fun exitBooksRestore() {
        try {
            process?.let {
                val target = it.currentState
                if (lifecycle.currentState != target) lifecycle.currentState = target
            }
        } finally {
            restoring.value = false
        }
    }
}
