package com.cznwiki.app.ui.screens

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject

/**
 * 首页无背景立绘（stand art）资源解析器。
 *
 * 设计：
 * 1. 本地内置立绘位于 assets/data/stand/stand_<两位ID>.png，运行时通过 assets/data/stand/index.json
 *    一次性载入可用 ID 集合（避免逐卡做 41 次 assets IO），记忆化缓存全局复用。
 * 2. 取图优先级：本地内置立绘 -> 远程 standImageUrl（dotgg 透明图）-> 带背景 imageUrl -> thumbUrl。
 * 3. index.json 缺失或损坏时退化为逐 ID 探测 assets 是否存在，保证功能不因数据缺失而中断。
 * 4. 图鉴页（CharacterListScreen）与详情页（CharacterDetailScreen）不使用本解析器，
 *    继续使用 imageUrl / thumbUrl 带背景卡面。
 */
object StandArtStore {

    private const val TAG = "StandArtStore"
    private const val INDEX_PATH = "data/stand/index.json"

    @Volatile
    private var cachedIds: Set<Int>? = null

    /** 本地立绘的 file:// 地址，配合 Coil 使用 */
    fun assetUrl(characterId: Int): String =
        "file:///android_asset/data/stand/stand_%02d.png".format(characterId)

    /** 该角色是否存在本地内置无背景立绘 */
    fun hasLocal(context: Context, characterId: Int): Boolean =
        ids(context).contains(characterId)

    /**
     * 解析首页角色卡最终使用的图片地址。
     * @param standImageUrl 数据库中角色 standImageUrl 字段（远程透明立绘）
     * @param imageUrl 原带背景卡面
     * @param thumbUrl 缩略图兜底
     */
    fun resolve(
        context: Context,
        characterId: Int,
        standImageUrl: String,
        imageUrl: String,
        thumbUrl: String
    ): String {
        if (hasLocal(context, characterId)) return assetUrl(characterId)
        if (standImageUrl.isNotBlank()) return standImageUrl
        if (imageUrl.isNotBlank()) return imageUrl
        return thumbUrl
    }

    private fun ids(context: Context): Set<Int> {
        cachedIds?.let { return it }
        return synchronized(this) {
            cachedIds ?: loadIds(context).also { cachedIds = it }
        }
    }

    private fun loadIds(context: Context): Set<Int> {
        try {
            val json = context.assets.open(INDEX_PATH).bufferedReader().use { it.readText() }
            val obj = Gson().fromJson(json, JsonObject::class.java)
            val arr = obj?.getAsJsonArray("ids")
            if (arr != null) {
                val set = HashSet<Int>(arr.size())
                arr.forEach { el ->
                    if (el.isJsonPrimitive) {
                        runCatching { set.add(el.asInt) }
                    }
                }
                if (set.isNotEmpty()) return set
            }
        } catch (e: Exception) {
            Log.w(TAG, "index.json unavailable, fallback to asset probing", e)
        }
        // 退化路径：逐个探测 assets 中是否存在 stand_XX.png
        val probed = HashSet<Int>()
        for (id in 1..200) {
            try {
                context.assets.open("data/stand/stand_%02d.png".format(id)).close()
                probed.add(id)
            } catch (e: Exception) {
                // 不存在则跳过
            }
        }
        return probed
    }
}
