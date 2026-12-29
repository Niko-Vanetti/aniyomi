package eu.kanade.tachiyomi.data.mangayomi

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.serialization.KSerializer

/**
 * The [LinkStore] on disk, in a database apart from the library: unlinking is emptying it, and no
 * backup carries what identifies this device.
 */
class SqlLinkStore(context: Context) :
    SQLiteOpenHelper(context, "mangayomi_link.db", null, 1), LinkStore {

    /** Titles are asked for all together and often. */
    private var titles: LinkedHashMap<Long, LinkedTitle>? = null

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        for (table in listOf(LINKED, INBOX)) {
            db.execSQL(
                """
                CREATE TABLE $table(
                    entity TEXT NOT NULL, id INTEGER NOT NULL, parent INTEGER, json TEXT NOT NULL,
                    PRIMARY KEY(entity, id)
                ) WITHOUT ROWID
                """,
            )
            db.execSQL("CREATE INDEX ${table}_parent ON $table(entity, parent)")
        }
        db.execSQL("CREATE TABLE meta(name TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    operator fun get(name: String): String? =
        readableDatabase.rawQuery("SELECT value FROM meta WHERE name = ?", arrayOf(name))
            .use { if (it.moveToFirst()) it.getString(0) else null }

    operator fun set(name: String, value: String?) {
        if (value == null) {
            writableDatabase.delete("meta", "name = ?", arrayOf(name))
        } else {
            val row = ContentValues().apply {
                put("name", name)
                put("value", value)
            }
            writableDatabase.insertWithOnConflict("meta", null, row, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun <T> transaction(block: () -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        var done = false
        try {
            return block().also {
                db.setTransactionSuccessful()
                done = true
            }
        } finally {
            db.endTransaction()
            if (!done) titles = null
        }
    }

    override var since: Long
        get() = get("since")?.toLong() ?: 0
        set(value) = set("since", value.toString())

    private fun <T> put(table: String, entity: String, id: Long, parent: Long?, type: KSerializer<T>, value: T) {
        val row = ContentValues().apply {
            put("entity", entity)
            put("id", id)
            put("parent", parent)
            put("json", syncJson.encodeToString(type, value))
        }
        writableDatabase.insertWithOnConflict(table, null, row, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun <T> list(table: String, entity: String, type: KSerializer<T>, where: String = "", value: Long? = null) =
        readableDatabase.rawQuery(
            "SELECT json FROM $table WHERE entity = ? $where",
            listOfNotNull(entity, value?.toString()).toTypedArray(),
        ).use { cursor ->
            buildList { while (cursor.moveToNext()) add(syncJson.decodeFromString(type, cursor.getString(0))) }
        }

    private fun <T> one(table: String, entity: String, id: Long, type: KSerializer<T>) =
        list(table, entity, type, "AND id = ?", id).firstOrNull()

    private fun <T> children(table: String, entity: String, parent: Long, type: KSerializer<T>) =
        list(table, entity, type, "AND parent = ?", parent)

    private fun delete(table: String, entity: String, id: Long, column: String = "id") {
        writableDatabase.delete(table, "entity = ? AND $column = ?", arrayOf(entity, id.toString()))
    }

    override fun categories() = list(LINKED, CATEGORY, LinkedCategory.serializer())
    override fun putCategory(category: LinkedCategory) =
        put(LINKED, CATEGORY, category.wire.clientId, null, LinkedCategory.serializer(), category)
    override fun removeCategory(clientId: Long) = delete(LINKED, CATEGORY, clientId)

    private fun allTitles() = titles ?: list(LINKED, TITLE, LinkedTitle.serializer())
        .associateByTo(LinkedHashMap()) { it.wire.clientId }
        .also { titles = it }

    override fun titles() = allTitles().values.toList()
    override fun title(clientId: Long) = allTitles()[clientId]
    override fun putTitle(title: LinkedTitle) {
        put(LINKED, TITLE, title.wire.clientId, null, LinkedTitle.serializer(), title)
        allTitles()[title.wire.clientId] = title
    }
    override fun removeTitle(clientId: Long) {
        delete(LINKED, TITLE, clientId)
        delete(LINKED, ITEM, clientId, "parent")
        allTitles().remove(clientId)
    }

    override fun items(titleClientId: Long) = children(LINKED, ITEM, titleClientId, LinkedItem.serializer())
    override fun item(clientId: Long) = one(LINKED, ITEM, clientId, LinkedItem.serializer())
    override fun putItems(items: List<LinkedItem>) = items.forEach {
        put(LINKED, ITEM, it.wire.clientId, it.wire.mangaClientId, LinkedItem.serializer(), it)
    }
    override fun removeItem(clientId: Long) = delete(LINKED, ITEM, clientId)

    override fun receiveCategories(rows: List<WireCategory>) =
        rows.forEach { put(INBOX, CATEGORY, it.clientId, null, WireCategory.serializer(), it) }
    override fun receiveTitles(rows: List<WireTitle>) =
        rows.forEach { put(INBOX, TITLE, it.clientId, it.clientId, WireTitle.serializer(), it) }
    override fun receiveItems(rows: List<WireItem>) =
        rows.forEach { put(INBOX, ITEM, it.clientId, it.mangaClientId, WireItem.serializer(), it) }
    override fun receiveHistories(rows: List<WireHistory>) =
        rows.forEach { put(INBOX, HISTORY, it.clientId, it.mangaClientId, WireHistory.serializer(), it) }

    override fun receivedCategories() = list(INBOX, CATEGORY, WireCategory.serializer())
    override fun receivedTitles() = list(INBOX, TITLE, WireTitle.serializer())
    override fun titlesWithNews(): Set<Long> =
        readableDatabase.rawQuery("SELECT DISTINCT parent FROM $INBOX WHERE parent IS NOT NULL", null)
            .use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
    override fun receivedTitle(clientId: Long) = one(INBOX, TITLE, clientId, WireTitle.serializer())
    override fun receivedItems(titleClientId: Long) = children(INBOX, ITEM, titleClientId, WireItem.serializer())
    override fun receivedHistories(titleClientId: Long) =
        children(INBOX, HISTORY, titleClientId, WireHistory.serializer())

    override fun discardReceivedCategories(itemType: String) =
        receivedCategories().filter { it.forItemType == itemType }.forEach { delete(INBOX, CATEGORY, it.clientId) }
    override fun discardReceived(titleClientId: Long) {
        writableDatabase.delete(INBOX, "parent = ?", arrayOf(titleClientId.toString()))
    }
    override fun discardReceivedRows(titles: List<Long>, items: List<Long>, histories: List<Long>) {
        titles.forEach(::discardReceived)
        items.forEach { delete(INBOX, ITEM, it) }
        histories.forEach { delete(INBOX, HISTORY, it) }
    }

    override fun clear() = transaction {
        writableDatabase.delete(LINKED, null, null)
        writableDatabase.delete(INBOX, null, null)
        since = 0
        titles = null
    }

    /** Forgets the PC and this device's identity too. */
    fun forgetEverything() = transaction {
        clear()
        writableDatabase.delete("meta", null, null)
        Unit
    }

    private companion object {
        const val LINKED = "linked"
        const val INBOX = "inbox"
        const val CATEGORY = "category"
        const val TITLE = "title"
        const val ITEM = "item"
        const val HISTORY = "history"
    }
}
