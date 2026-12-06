package com.hans.aura.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Opens a database built from each exported schema; Room validates the migrated tables on open. */
@RunWith(RobolectricTestRunner::class)
class CacheMigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun create(name: String, version: Int) {
        val schema = Json.parseToJsonElement(File("schemas/com.hans.aura.data.CacheDatabase/$version.json").readText())
            .jsonObject.getValue("database").jsonObject
        val file = context.getDatabasePath(name).apply { parentFile!!.mkdirs(); delete() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            schema.getValue("entities").jsonArray.map { it.jsonObject }.forEach { entity ->
                val table = entity.getValue("tableName").jsonPrimitive.content
                val indices = entity["indices"]?.jsonArray.orEmpty().map { it.jsonObject }
                (listOf(entity) + indices).forEach {
                    db.execSQL(it.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
            db.execSQL("INSERT INTO library_lists VALUES ('kept', 7, '[]')")
            db.version = version
        }
    }

    private fun open(name: String) = Room.databaseBuilder(context, CacheDatabase::class.java, name)
        .addMigrations(*CacheDatabase.MIGRATIONS).allowMainThreadQueries().build()

    @Test
    fun `version 1 gains the index and keeps its cached lists`() {
        create("from1.db", 1)
        val db = open("from1.db")
        try {
            assertEquals(7L, db.cacheDao().list("kept")!!.savedAtMs)
            val id = db.libraryIndexDao().insertScope(IndexScope(key = "k"))
            assertEquals(id, db.libraryIndexDao().scope("k")!!.id)
        } finally {
            db.close()
        }
    }
}
