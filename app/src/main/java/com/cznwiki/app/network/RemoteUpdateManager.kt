package com.cznwiki.app.network

import android.content.Context
import android.util.Log
import com.cznwiki.app.data.LocalDataManager
import com.cznwiki.app.data.database.AppDatabase
import com.cznwiki.app.data.entity.*
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.pow

/**
 * Remote update manager for syncing wiki data from a remote source.
 *
 * Architecture:
 * - Remote repo (e.g., GitHub) hosts version.json + data JSON files
 * - App checks version.json on startup (silent background) or manual trigger
 * - If remote version > local version, downloads new data files
 * - Imports downloaded data into Room database
 *
 * Enhanced features:
 * - Silent background check on startup (no UI popup)
 * - Exponential backoff retry (max 3 attempts) on failure
 * - Fine-grained download progress callbacks (per-file byte tracing)
 */
class RemoteUpdateManager(
    private val context: Context,
    private val database: AppDatabase
) {
    companion object {
        private const val TAG = "RemoteUpdate"
        private const val PREFS_NAME = "czn_remote_update"
        private const val KEY_DATA_VERSION = "data_version"
        private const val KEY_LAST_CHECK = "last_check_time"
        private const val KEY_LAST_SILENT_CHECK = "last_silent_check_time"

        // Retry configuration
        private const val MAX_RETRIES = 3
        private const val BASE_RETRY_DELAY_MS = 2_000L   // 2s base
        private const val MAX_RETRY_DELAY_MS = 30_000L   // 30s cap

        // 静默检查间隔：成功（含"已是最新"）后 1 小时内不再检查
        private const val SILENT_CHECK_INTERVAL_MS = 3_600_000L
        // 静默检查明确失败后的重试间隔：10 分钟（不再锁死一小时）
        private const val SILENT_RETRY_INTERVAL_MS = 600_000L
        // 上次静默检查的结论是否成功（决定用哪个间隔）
        private const val KEY_LAST_SILENT_OK = "last_silent_ok"

        // Base URL for remote data repo (主源：GitHub raw)
        private const val BASE_URL = "https://raw.githubusercontent.com/Nandy5474/czn-wiki-app/main/data/"
        // 镜像源：jsDelivr CDN（@main 固定分支，国内可达性好）
        private const val MIRROR_CDN_BASE = "https://cdn.jsdelivr.net/gh/Nandy5474/czn-wiki-app@main/data/"
        // 镜像源：ghproxy 反代（raw 的 HTTP 转发）
        private const val MIRROR_GHPROXY_BASE = "https://ghproxy.net/https://raw.githubusercontent.com/Nandy5474/czn-wiki-app/main/data/"
        // 镜像源：gh-proxy 反代（备用）
        private const val MIRROR_GHPROXY2_BASE = "https://gh-proxy.com/https://raw.githubusercontent.com/Nandy5474/czn-wiki-app/main/data/"
        private const val VERSION_URL = "${BASE_URL}version.json"
        private const val CHARACTERS_URL = "${BASE_URL}characters.json"
        private const val CARDS_URL = "${BASE_URL}cards.json"
        private const val SELF_AWARENESS_URL = "${BASE_URL}self_awareness.json"
        private const val USER_COLLECTION_URL = "${BASE_URL}user_collection.json"
        private const val EVENTS_URL = "${BASE_URL}events.json"
        private const val BANNERS_URL = "${BASE_URL}banners.json"
        private const val PARTNERS_URL = "${BASE_URL}partners.json"

        @Volatile
        private var instance: RemoteUpdateManager? = null

        fun getInstance(context: Context, database: AppDatabase): RemoteUpdateManager {
            return instance ?: synchronized(this) {
                instance ?: RemoteUpdateManager(context.applicationContext, database).also { instance = it }
            }
        }
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // ===================== Progress Callback =====================

    /**
     * Fine-grained download progress information.
     * @param fileLabel    Human-readable file name (e.g. "角色数据")
     * @param bytesRead    Bytes downloaded so far
     * @param totalBytes   Expected total bytes (-1 if unknown)
     * @param filesDone    Number of files fully downloaded
     * @param totalFiles   Total number of files to download
     * @param stage        Current stage description
     */
    data class DownloadProgress(
        val fileLabel: String,
        val bytesRead: Long,
        val totalBytes: Long,
        val filesDone: Int,
        val totalFiles: Int,
        val stage: String
    )

    data class RemoteVersion(
        val version: String = "0",
        val version_code: Int = 0,
        val characters_url: String = CHARACTERS_URL,
        val cards_url: String = CARDS_URL,
        val self_awareness_url: String = SELF_AWARENESS_URL,
        val user_collection_url: String = USER_COLLECTION_URL,
        val events_url: String = EVENTS_URL,
        val banners_url: String = BANNERS_URL,
        val partners_url: String = PARTNERS_URL,
        val update_date: String = "",
        val changelog: String = ""
    )

    data class UpdateResult(
        val success: Boolean,
        val message: String,
        val version: Int = 0,
        val remoteVersion: String = "",
        val update_date: String = "",
        val charsUpdated: Int = 0,
        val cardsUpdated: Int = 0,
        val saUpdated: Int = 0,
        val userCollUpdated: Int = 0,
        val eventsUpdated: Int = 0,
        val bannersUpdated: Int = 0,
        val partnersUpdated: Int = 0
    )

    /** Get current local data version */
    fun getLocalVersion(): Int = prefs.getInt(KEY_DATA_VERSION, 0)

    /** Set local data version */
    private fun setLocalVersion(version: Int) {
        prefs.edit().putInt(KEY_DATA_VERSION, version).apply()
    }

    sealed class UpdateStatus {
        data object Checking : UpdateStatus()
        data class Downloading(val step: String) : UpdateStatus()
        data class Progress(val progress: DownloadProgress) : UpdateStatus()
        data class Done(val result: UpdateResult) : UpdateStatus()
        data class Error(val message: String) : UpdateStatus()
    }

    // ===================== Silent Background Check =====================

    /**
     * Perform a silent background update check on app startup.
     * - Does NOT show any UI dialogs to the user
     * - Respects a minimum interval (SILENT_CHECK_INTERVAL_MS) to avoid excessive network calls
     * - On failure: silently retries up to MAX_RETRIES with exponential backoff
     * - On success (update found): performs full data sync silently
     *
     * Call this from Application.onCreate() or main Activity onCreate().
     */
    fun startSilentBackgroundCheck() {
        scope.launch {
            val lastCheck = prefs.getLong(KEY_LAST_SILENT_CHECK, 0L)
            val lastOk = prefs.getBoolean(KEY_LAST_SILENT_OK, true)
            // 上一次成功 → 1 小时；上一次失败 → 10 分钟（允许较快重试）
            val interval = if (lastOk) SILENT_CHECK_INTERVAL_MS else SILENT_RETRY_INTERVAL_MS
            val now = System.currentTimeMillis()
            if (lastCheck > 0L && now - lastCheck < interval) {
                Log.d(TAG, "Silent check skipped: last check was ${(now - lastCheck) / 1000}s ago, interval=${interval / 1000}s")
                return@launch
            }

            Log.i(TAG, "Starting silent background update check...")

            val result = checkForUpdateWithRetry(onStatus = { /* silent — no UI callback */ })

            // 关键修复：时间戳只在拿到明确结论后写入，
            // 避免"发起检查即写时间戳 → 失败后 1 小时内不再重试"的静默卡死
            prefs.edit()
                .putLong(KEY_LAST_SILENT_CHECK, System.currentTimeMillis())
                .putBoolean(KEY_LAST_SILENT_OK, result.success)
                .apply()

            if (result.success) {
                Log.i(TAG, "Silent check done: ${result.message}")
            } else {
                Log.w(TAG, "Silent check failed (will retry in ${SILENT_RETRY_INTERVAL_MS / 60_000}min): ${result.message}")
            }
        }
    }

    // ===================== Retry with Exponential Backoff =====================

    /**
     * Wraps checkForUpdate with exponential-backoff retry logic.
     * On failure, retries up to MAX_RETRIES times with delays: 2s, 4s, 8s, ...
     * capped at MAX_RETRY_DELAY_MS.
     *
     * @param onStatus  Optional UI callback (not used during silent checks).
     */
    private suspend fun checkForUpdateWithRetry(
        onStatus: (UpdateStatus) -> Unit = {}
    ): UpdateResult {
        var lastResult: UpdateResult? = null

        for (attempt in 0..MAX_RETRIES) {
            if (attempt > 0) {
                val delayMs = min(
                    (BASE_RETRY_DELAY_MS * 2.0.pow(attempt - 1)).toLong(),
                    MAX_RETRY_DELAY_MS
                )
                Log.i(TAG, "Retry attempt $attempt/$MAX_RETRIES after ${delayMs}ms backoff")
                delay(delayMs)
            }

            try {
                val result = checkForUpdate(onStatus)
                if (result.success) return result
                lastResult = result
            } catch (e: Exception) {
                Log.w(TAG, "Attempt $attempt failed", e)
                lastResult = UpdateResult(false, "尝试 $attempt 失败: ${e.message}")
            }
        }

        return lastResult ?: UpdateResult(false, "更新失败: 已重试 $MAX_RETRIES 次")
    }

    // ===================== Main Update Check =====================

    /** Check if update is available (non-blocking, returns via callback).
     *  With progress callback support for fine-grained download tracking. */
    suspend fun checkForUpdate(onStatus: (UpdateStatus) -> Unit = {}): UpdateResult = withContext(Dispatchers.IO) {
        try {
            onStatus(UpdateStatus.Checking)
            // 多源兜底：raw → jsDelivr → ghproxy → gh-proxy，全部失败才报错
            val versionJson = fetchWithFallback(VERSION_URL) ?: return@withContext UpdateResult(
                false, "无法连接到更新服务器（已尝试 GitHub raw / jsDelivr / ghproxy 全部失败，请检查网络后重试）",
                version = getLocalVersion()
            )

            val remoteVersion: RemoteVersion = gson.fromJson(versionJson, RemoteVersion::class.java)
            val localVersion = getLocalVersion()

            // Compare using version_code (integer)
            val remoteVerNum = remoteVersion.version_code
            if (remoteVerNum <= localVersion) {
                prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
                return@withContext UpdateResult(true, "数据已是最新", localVersion)
            }

            // === 远程更新前：保存用户修改到 LocalDataManager ===
            val localDataMgr = LocalDataManager.getInstance(context)
            val savedCount = localDataMgr.snapshotUserModsBeforeRemoteUpdate(database)
            if (savedCount > 0) {
                Log.i(TAG, "Saved $savedCount user collection entries before remote update")
            }

            // Build download list（六表：任一失败则本轮不推进版本号）
            data class DownloadTask(val label: String, val url: String)
            val tasks = listOf(
                DownloadTask("角色数据", remoteVersion.characters_url),
                DownloadTask("卡牌数据", remoteVersion.cards_url),
                DownloadTask("命座数据", remoteVersion.self_awareness_url),
                DownloadTask("活动数据", remoteVersion.events_url),
                DownloadTask("卡池数据", remoteVersion.banners_url),
                DownloadTask("伙伴数据", remoteVersion.partners_url)
            )
            val totalFiles = tasks.size
            val failures = mutableListOf<String>()

            var charsUpdated = 0
            var cardsUpdated = 0
            var saUpdated = 0
            var eventsUpdated = 0
            var bannersUpdated = 0
            var partnersUpdated = 0

            for ((index, task) in tasks.withIndex()) {
                onStatus(UpdateStatus.Downloading(task.label))
                val json = downloadTableWithFallback(task.url, onStatus, task.label, index, totalFiles)
                if (json.isNullOrBlank()) {
                    failures.add("${task.label}(全部数据源不可达)")
                    Log.w(TAG, "All mirrors failed for ${task.label}")
                    continue
                }
                try {
                    when (index) {
                        0 -> {
                            val chars: List<CharacterEntity> = parseCharacters(json, gson)
                            if (chars.isEmpty()) failures.add("角色数据(解析为空)")
                            else {
                                database.characterDao().insertAll(chars)
                                charsUpdated = chars.size
                            }
                        }
                        1 -> {
                            val cards: List<CardEntity> = gson.fromJson(
                                json, object : TypeToken<List<CardEntity>>() {}.type
                            )
                            if (cards.isEmpty()) failures.add("卡牌数据(解析为空)")
                            else {
                                database.cardDao().insertAll(cards)
                                cardsUpdated = cards.size
                            }
                        }
                        2 -> {
                            val saList: List<SelfAwarenessEntity> = gson.fromJson(
                                json, object : TypeToken<List<SelfAwarenessEntity>>() {}.type
                            )
                            if (saList.isEmpty()) failures.add("命座数据(解析为空)")
                            else {
                                database.selfAwarenessDao().insertAll(saList)
                                saUpdated = saList.size
                            }
                        }
                        3 -> {
                            val events: List<EventEntity> = gson.fromJson(
                                json, object : TypeToken<List<EventEntity>>() {}.type
                            )
                            if (events.isEmpty()) failures.add("活动数据(解析为空)")
                            else {
                                database.eventDao().insertAll(events)
                                eventsUpdated = events.size
                            }
                        }
                        4 -> {
                            val banners: List<BannerEntity> = gson.fromJson(
                                json, object : TypeToken<List<BannerEntity>>() {}.type
                            )
                            if (banners.isEmpty()) failures.add("卡池数据(解析为空)")
                            else {
                                database.bannerDao().insertAll(banners)
                                bannersUpdated = banners.size
                            }
                        }
                        else -> {
                            val partners: List<PartnerEntity> = parsePartners(json, gson)
                            if (partners.isEmpty()) failures.add("伙伴数据(解析为空)")
                            else {
                                database.partnerDao().insertAll(partners)
                                partnersUpdated = partners.size
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to import ${task.label}", e)
                    failures.add("${task.label}(入库失败: ${e.message})")
                }
            }

            // Notify final progress: all files attempted
            onStatus(UpdateStatus.Progress(DownloadProgress(
                fileLabel = "完成",
                bytesRead = 0,
                totalBytes = 0,
                filesDone = totalFiles,
                totalFiles = totalFiles,
                stage = "import"
            )))

            // === 远程更新后：回灌用户修改到 Room ===
            // 注意：不再从远程下载 user_collection.json 覆盖用户数据
            localDataMgr.reapplyUserModsAfterRemoteUpdate(database)

            prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()

            // 关键修复：只有六表全部下载并入库成功才推进版本号；
            // 任一失败 → 保留旧版本号，使下次检查仍会重试（不再"失败也推进导致永久卡死"）
            if (failures.isNotEmpty()) {
                Log.w(TAG, "Remote update incomplete (version stays at v$localVersion): ${failures.joinToString("; ")}")
                return@withContext UpdateResult(
                    success = false,
                    message = "数据更新未完成（${failures.size}/$totalFiles 项失败）：${failures.joinToString("；")}。已保留当前版本 v$localVersion，稍后会自动重试",
                    version = localVersion,
                    remoteVersion = remoteVersion.version,
                    charsUpdated = charsUpdated,
                    cardsUpdated = cardsUpdated,
                    saUpdated = saUpdated,
                    userCollUpdated = savedCount,
                    eventsUpdated = eventsUpdated,
                    bannersUpdated = bannersUpdated,
                    partnersUpdated = partnersUpdated,
                    update_date = remoteVersion.update_date
                )
            }

            setLocalVersion(remoteVerNum)
            Log.i(TAG, "Remote update complete: v$localVersion -> v$remoteVerNum")

            UpdateResult(
                success = true,
                message = remoteVersion.changelog.ifBlank { "数据已更新到 v${remoteVersion.version}" },
                version = remoteVerNum,
                remoteVersion = remoteVersion.version,
                charsUpdated = charsUpdated,
                cardsUpdated = cardsUpdated,
                saUpdated = saUpdated,
                userCollUpdated = savedCount,
                eventsUpdated = eventsUpdated,
                bannersUpdated = bannersUpdated,
                partnersUpdated = partnersUpdated,
                update_date = remoteVersion.update_date
            )
        } catch (e: Exception) {
            Log.e(TAG, "Update check failed", e)
            UpdateResult(false, "更新失败: ${e.message}")
        }
    }

    /** Force re-import from bundled assets */
    suspend fun resetToBundledData(): UpdateResult = withContext(Dispatchers.IO) {
        try {
            val previous = getLocalVersion()

            // 修复：内置数据 ≠ 远程最新数据。版本号必须归零，
            // 否则下次检查会因 remoteVerNum <= localVersion 误判"已是最新"而永不更新
            setLocalVersion(0)
            prefs.edit()
                .putLong(KEY_LAST_CHECK, 0L)
                .putLong(KEY_LAST_SILENT_CHECK, 0L)
                .putBoolean(KEY_LAST_SILENT_OK, false)
                .apply()

            // Re-import from assets
            seedDatabaseFromAssets(context, database)

            UpdateResult(
                true,
                "已恢复内置数据（原 OTA 版本 v$previous 已置零），请点「强制检查更新」重新拉取远程数据",
                0
            )
        } catch (e: Exception) {
            UpdateResult(false, "重置失败: ${e.message}")
        }
    }

    // ===================== Networking =====================

    /**
     * Fetch URL with fine-grained progress tracking.
     * Reads response body in 8KB chunks, reporting bytes read vs. content-length.
     * Falls back gracefully if content-length is unknown (totalBytes = -1).
     */
    private fun fetchUrlWithProgress(
        url: String,
        onStatus: (UpdateStatus) -> Unit,
        fileLabel: String,
        filesDone: Int,
        totalFiles: Int
    ): String? {
        val request = Request.Builder().url(url).build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "HTTP ${response.code} for $url")
                    return null
                }

                val body = response.body ?: return null
                val contentLength = body.contentLength()
                val source: BufferedSource = body.source()
                val buffer = Buffer()
                var bytesRead = 0L

                while (!source.exhausted()) {
                    val read = source.read(buffer, 8192)
                    if (read == -1L) break
                    bytesRead += read
                    onStatus(UpdateStatus.Progress(DownloadProgress(
                        fileLabel = fileLabel,
                        bytesRead = bytesRead,
                        totalBytes = contentLength,
                        filesDone = filesDone,
                        totalFiles = totalFiles,
                        stage = "downloading"
                    )))
                }

                buffer.readUtf8()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Fetch failed: $url", e)
            null
        }
    }

    /**
     * 由任意数据源 URL 推导候选源列表（顺序：主源 → GitHub raw → jsDelivr → ghproxy → gh-proxy）
     * 镜像只保留仓库 data/ 目录下的同名文件，避免把外部资源错误重写。
     */
    private fun candidateUrls(primaryUrl: String): List<String> {
        val name = primaryUrl.substringBefore('?').trimEnd('/').substringAfterLast('/')
        if (name.isBlank()) return listOf(primaryUrl)
        return listOf(
            primaryUrl,
            BASE_URL + name,
            MIRROR_CDN_BASE + name,
            MIRROR_GHPROXY_BASE + name,
            MIRROR_GHPROXY2_BASE + name
        ).distinct()
    }

    /** 依次尝试候选源，任一成功即返回内容；全部失败返回 null */
    private fun fetchWithFallback(primaryUrl: String): String? {
        for (candidate in candidateUrls(primaryUrl)) {
            val body = fetchUrl(candidate)
            if (!body.isNullOrBlank()) {
                if (candidate != primaryUrl) Log.i(TAG, "Fallback source OK: $candidate")
                return body
            }
            Log.w(TAG, "Source failed, trying next: $candidate")
        }
        Log.e(TAG, "All sources failed for $primaryUrl")
        return null
    }

    /** 单个表的多源下载：任一源成功即返回内容；全部失败返回 null（由调用方记为失败项） */
    private fun downloadTableWithFallback(
        primaryUrl: String,
        onStatus: (UpdateStatus) -> Unit,
        fileLabel: String,
        filesDone: Int,
        totalFiles: Int
    ): String? {
        for (candidate in candidateUrls(primaryUrl)) {
            val body = fetchUrlWithProgress(candidate, onStatus, fileLabel, filesDone, totalFiles)
            if (!body.isNullOrBlank()) {
                if (candidate != primaryUrl) Log.i(TAG, "Fallback download OK for $fileLabel: $candidate")
                return body
            }
            Log.w(TAG, "Download source failed for $fileLabel: $candidate")
        }
        return null
    }

    private fun fetchUrl(url: String): String? {
        val request = Request.Builder().url(url).build()
        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    response.body?.string()
                } else {
                    Log.w(TAG, "HTTP ${response.code} for $url")
                    null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Fetch failed: $url", e)
            null
        }
    }
}

// Re-export seeding function
private suspend fun seedDatabaseFromAssets(context: Context, database: AppDatabase) {
    com.cznwiki.app.data.database.seedDatabaseFromAssets(context, database)
}
