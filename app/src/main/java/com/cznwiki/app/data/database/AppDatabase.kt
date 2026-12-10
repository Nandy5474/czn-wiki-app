package com.cznwiki.app.data.database

import android.content.Context
import android.util.Log
import androidx.room.*
import androidx.room.migration.Migration
import com.cznwiki.app.data.entity.*
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken

@Database(
    entities = [
        CharacterEntity::class, CardEntity::class, SelfAwarenessEntity::class,
        UserCollectionEntity::class, EventEntity::class, BannerEntity::class,
        TeamEntity::class, PartnerEntity::class
    ],
    version = 9,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun characterDao(): CharacterDao
    abstract fun cardDao(): CardDao
    abstract fun selfAwarenessDao(): SelfAwarenessDao
    abstract fun userCollectionDao(): UserCollectionDao
    abstract fun eventDao(): EventDao
    abstract fun bannerDao(): BannerDao
    abstract fun teamDao(): TeamDao
    abstract fun partnerDao(): PartnerDao

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `partners` (`id` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, `nameEn` TEXT NOT NULL, `slug` TEXT NOT NULL, " +
                        "`rarity` INTEGER NOT NULL, `className` TEXT NOT NULL, `classEn` TEXT NOT NULL, " +
                        "`faction` TEXT NOT NULL, `factionEn` TEXT NOT NULL, `stats` TEXT NOT NULL, " +
                        "`passiveName` TEXT NOT NULL, `passiveDesc` TEXT NOT NULL, `egoName` TEXT NOT NULL, " +
                        "`egoDesc` TEXT NOT NULL, `egoCost` INTEGER NOT NULL, `thumbUrl` TEXT NOT NULL, " +
                        "`imageUrl` TEXT NOT NULL, `source` TEXT NOT NULL, PRIMARY KEY(`id`))"
                )
            }
        }

        // v6 -> v7：仅新增列，不破坏现有表
        // 注意：v3.0.3 曾漏掉 events.status 导致启动崩溃（Migration didn't properly handle: events），v3.0.4 补上
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `user_collection` ADD COLUMN `favorite` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `banners` ADD COLUMN `status` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `events` ADD COLUMN `status` TEXT NOT NULL DEFAULT ''")
            }
        }

        // v7 -> v8：兜底修复已处于 v7 的库（v3.0.3 迁移执行后崩溃残留），幂等补 events.status
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                val hasStatus = db.query("PRAGMA table_info(`events`)").use { cursor ->
                    var found = false
                    while (cursor.moveToNext()) {
                        if (cursor.getString(1) == "status") { found = true; break }
                    }
                    found
                }
                if (!hasStatus) {
                    db.execSQL("ALTER TABLE `events` ADD COLUMN `status` TEXT NOT NULL DEFAULT ''")
                }
            }
        }

        // v8 -> v9：characters 表新增 standImageUrl（角色无背景透明立绘），幂等补列
        // 首页使用无背景立绘，图鉴/详情页继续使用 imageUrl/thumbUrl 带背景卡面
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                val hasStand = db.query("PRAGMA table_info(`characters`)").use { cursor ->
                    var found = false
                    while (cursor.moveToNext()) {
                        if (cursor.getString(1) == "standImageUrl") { found = true; break }
                    }
                    found
                }
                if (!hasStand) {
                    db.execSQL("ALTER TABLE `characters` ADD COLUMN `standImageUrl` TEXT NOT NULL DEFAULT ''")
                }
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(context, AppDatabase::class.java, "czn_wiki.db")
                    .addMigrations(MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}

suspend fun seedDatabaseFromAssets(context: Context, database: AppDatabase) {
    val gson = Gson()

    try {
        val charJson = context.assets.open("data/characters.json").bufferedReader().use { it.readText() }
        val charList: List<CharacterEntity> = try {
            gson.fromJson(charJson, object : TypeToken<List<CharacterEntity>>() {}.type)
        } catch (e: JsonParseException) {
            // Fallback: try warpped object format {"characters": [...]}
            Log.w("AppDatabase", "characters.json is not a top-level array, trying wrapped object format", e)
            try {
                val wrapped = gson.fromJson(charJson, Map::class.java)
                val innerList = wrapped["characters"]
                gson.fromJson(gson.toJson(innerList), object : TypeToken<List<CharacterEntity>>() {}.type)
            } catch (e2: Exception) {
                Log.e("AppDatabase", "Failed to parse characters.json in both formats", e2)
                throw e
            }
        }
        if (charList.isNotEmpty()) {
            database.characterDao().insertAll(charList)
            Log.i("AppDatabase", "Seeded ${charList.size} characters from assets")
        } else {
            Log.w("AppDatabase", "characters.json parsed but returned empty list")
        }
    } catch (e: Exception) {
        Log.e("AppDatabase", "FATAL: Failed to seed characters from assets", e)
    }

    try {
        val cardsJson = context.assets.open("data/cards.json").bufferedReader().use { it.readText() }
        val cardList: List<CardEntity> = gson.fromJson(
            cardsJson,
            object : TypeToken<List<CardEntity>>() {}.type
        )
        if (cardList.isNotEmpty()) database.cardDao().insertAll(cardList)
    } catch (e: Exception) {
        Log.e("AppDatabase", "Failed to seed cards from assets", e)
    }

    try {
        val saJson = context.assets.open("data/self_awareness.json").bufferedReader().use { it.readText() }
        val saList: List<SelfAwarenessEntity> = gson.fromJson(
            saJson,
            object : TypeToken<List<SelfAwarenessEntity>>() {}.type
        )
        if (saList.isNotEmpty()) database.selfAwarenessDao().insertAll(saList)
    } catch (e: Exception) {
        Log.e("AppDatabase", "Failed to seed self_awareness from assets", e)
    }

    try {
        val ucJson = context.assets.open("data/user_collection.json").bufferedReader().use { it.readText() }
        val ucList: List<UserCollectionEntity> = gson.fromJson(
            ucJson,
            object : TypeToken<List<UserCollectionEntity>>() {}.type
        )
        if (ucList.isNotEmpty()) database.userCollectionDao().insertAll(ucList)
    } catch (e: Exception) {
        Log.e("AppDatabase", "Failed to seed user_collection from assets", e)
    }

    try {
        val eventsJson = context.assets.open("data/events.json").bufferedReader().use { it.readText() }
        val eventList: List<EventEntity> = gson.fromJson(
            eventsJson,
            object : TypeToken<List<EventEntity>>() {}.type
        )
        if (eventList.isNotEmpty()) database.eventDao().insertAll(eventList)
    } catch (e: Exception) {
        Log.e("AppDatabase", "Failed to seed events from assets", e)
    }

    try {
        val bannerJson = context.assets.open("data/banners.json").bufferedReader().use { it.readText() }
        val bannerList: List<BannerEntity> = gson.fromJson(
            bannerJson,
            object : TypeToken<List<BannerEntity>>() {}.type
        )
        if (bannerList.isNotEmpty()) database.bannerDao().insertAll(bannerList)
    } catch (e: Exception) {
        Log.e("AppDatabase", "Failed to seed banners from assets", e)
    }

    try {
        val partnersJson = context.assets.open("data/partners.json").bufferedReader().use { it.readText() }
        val partnersList: List<PartnerEntity> = parsePartners(partnersJson, gson)
        if (partnersList.isNotEmpty()) database.partnerDao().insertAll(partnersList)
    } catch (e: Exception) {
        Log.e("AppDatabase", "Failed to seed partners from assets", e)
    }
}
