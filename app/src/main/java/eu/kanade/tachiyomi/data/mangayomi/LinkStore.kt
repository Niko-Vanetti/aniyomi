package eu.kanade.tachiyomi.data.mangayomi

import kotlinx.serialization.Serializable

/**
 * A title both apps have: [wire] is the last version both agreed on, the base every later change
 * on either side is compared with.
 */
@Serializable
data class LinkedTitle(
    val wire: WireTitle,
    val localId: Long,
    /** The title's address here, to notice when [localId] was given to another title. */
    val localUrl: String,
    /** What the local title looked like when it was last in step: when equal, nothing to do. */
    val localState: Int? = null,
    /** Deleted on the PC: kept so it is not sent back, unless it is added to the library again. */
    val gone: Boolean = false,
)

@Serializable
data class LinkedItem(
    val wire: WireItem,
    val localId: Long?,
    val history: WireHistory? = null,
    val gone: Boolean = false,
)

@Serializable
data class LinkedCategory(
    val wire: WireCategory,
    val localId: Long,
    /** Deleted on the PC, and still to be deleted here. */
    val gone: Boolean = false,
)

/**
 * What this device remembers of its link with the PC.
 *
 * Rows from the PC first go to the inbox and leave it once merged into the library, so a sync cut
 * short goes on where it stopped. Titles of a source this device lacks stay there until it has it.
 */
interface LinkStore {
    fun <T> transaction(block: () -> T): T

    /** The PC's `syncedAt` of the last answer: only what changed after it is asked for. */
    var since: Long

    fun categories(): List<LinkedCategory>
    fun putCategory(category: LinkedCategory)
    fun removeCategory(clientId: Long)

    fun titles(): List<LinkedTitle>
    fun title(clientId: Long): LinkedTitle?
    fun putTitle(title: LinkedTitle)

    /** Forgets the title, its items included. */
    fun removeTitle(clientId: Long)

    fun items(titleClientId: Long): List<LinkedItem>
    fun item(clientId: Long): LinkedItem?
    fun putItems(items: List<LinkedItem>)
    fun removeItem(clientId: Long)

    fun receiveCategories(rows: List<WireCategory>)
    fun receiveTitles(rows: List<WireTitle>)
    fun receiveItems(rows: List<WireItem>)
    fun receiveHistories(rows: List<WireHistory>)

    fun receivedCategories(): List<WireCategory>
    fun receivedTitles(): List<WireTitle>

    /** Titles with rows in the inbox, whether or not the title itself is among them. */
    fun titlesWithNews(): Set<Long>
    fun receivedTitle(clientId: Long): WireTitle?
    fun receivedItems(titleClientId: Long): List<WireItem>
    fun receivedHistories(titleClientId: Long): List<WireHistory>

    fun discardReceivedCategories(itemType: String)

    /** Empties the inbox of a title. */
    fun discardReceived(titleClientId: Long)

    /** Drops rows the PC deleted from the inbox. */
    fun discardReceivedRows(titles: List<Long>, items: List<Long>, histories: List<Long>)

    /** Starts over, as with a PC never seen before. */
    fun clear()
}

class MemoryLinkStore : LinkStore {
    override var since = 0L
    private val categories = LinkedHashMap<Long, LinkedCategory>()
    private val titles = LinkedHashMap<Long, LinkedTitle>()
    private val items = LinkedHashMap<Long, LinkedItem>()
    private val newCategories = LinkedHashMap<Long, WireCategory>()
    private val newTitles = LinkedHashMap<Long, WireTitle>()
    private val newItems = LinkedHashMap<Long, WireItem>()
    private val newHistories = LinkedHashMap<Long, WireHistory>()

    override fun <T> transaction(block: () -> T) = block()

    override fun categories() = categories.values.toList()
    override fun putCategory(category: LinkedCategory) {
        categories[category.wire.clientId] = category
    }
    override fun removeCategory(clientId: Long) {
        categories.remove(clientId)
    }

    override fun titles() = titles.values.toList()
    override fun title(clientId: Long) = titles[clientId]
    override fun putTitle(title: LinkedTitle) {
        titles[title.wire.clientId] = title
    }
    override fun removeTitle(clientId: Long) {
        titles.remove(clientId)
        items.values.removeAll { it.wire.mangaClientId == clientId }
    }

    override fun items(titleClientId: Long) = items.values.filter { it.wire.mangaClientId == titleClientId }
    override fun item(clientId: Long) = items[clientId]
    override fun putItems(items: List<LinkedItem>) = items.forEach { this.items[it.wire.clientId] = it }
    override fun removeItem(clientId: Long) {
        items.remove(clientId)
    }

    override fun receiveCategories(rows: List<WireCategory>) = rows.forEach { newCategories[it.clientId] = it }
    override fun receiveTitles(rows: List<WireTitle>) = rows.forEach { newTitles[it.clientId] = it }
    override fun receiveItems(rows: List<WireItem>) = rows.forEach { newItems[it.clientId] = it }
    override fun receiveHistories(rows: List<WireHistory>) = rows.forEach { newHistories[it.clientId] = it }

    override fun receivedCategories() = newCategories.values.toList()
    override fun receivedTitles() = newTitles.values.toList()
    override fun titlesWithNews() = newTitles.keys +
        newItems.values.map { it.mangaClientId } +
        newHistories.values.map { it.mangaClientId }
    override fun receivedTitle(clientId: Long) = newTitles[clientId]
    override fun receivedItems(titleClientId: Long) = newItems.values.filter { it.mangaClientId == titleClientId }
    override fun receivedHistories(titleClientId: Long) =
        newHistories.values.filter { it.mangaClientId == titleClientId }

    override fun discardReceivedCategories(itemType: String) {
        newCategories.values.removeAll { it.forItemType == itemType }
    }
    override fun discardReceived(titleClientId: Long) {
        newTitles.remove(titleClientId)
        newItems.values.removeAll { it.mangaClientId == titleClientId }
        newHistories.values.removeAll { it.mangaClientId == titleClientId }
    }
    override fun discardReceivedRows(titles: List<Long>, items: List<Long>, histories: List<Long>) {
        titles.forEach(::discardReceived)
        newItems.keys.removeAll(items.toSet())
        newHistories.keys.removeAll(histories.toSet())
    }

    override fun clear() {
        since = 0
        listOf(categories, titles, items, newCategories, newTitles, newItems, newHistories).forEach { it.clear() }
    }
}
