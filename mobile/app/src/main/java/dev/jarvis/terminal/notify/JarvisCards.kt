package dev.jarvis.terminal.notify

import dev.jarvis.terminal.llm.HubNotifications
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The hub's agent cards, held where the UI can draw them.
 *
 * The hub already sends one notification per job (working → queued → done) and one for the pause
 * switch. The phone used to show both only as Android notifications — a plain overlay with the
 * system's styling, and nothing at all inside the app. The service mirrors them here so the HUD
 * can render them as its own components, and skips the system notification while the app is
 * visible, so the same card is never on screen twice.
 */
object JarvisCards {

    /** One live job, one done job, one control card is all the HUD ever needs to show at once. */
    private const val MAX = 3

    private val _items = MutableStateFlow<List<HubNotifications.Item>>(emptyList())
    val items: StateFlow<List<HubNotifications.Item>> = _items.asStateFlow()

    /** The hub re-emits under the same id when a card changes, so an update replaces its card. */
    fun upsert(item: HubNotifications.Item) {
        if (item.kind != "agent") return
        val others = _items.value.filterNot { it.id == item.id }
        _items.value = (others + item).takeLast(MAX)
    }

    fun remove(id: String) {
        _items.value = _items.value.filterNot { it.id == id }
    }

    fun clear() {
        _items.value = emptyList()
    }
}
