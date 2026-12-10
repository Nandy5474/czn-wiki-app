---
AIGC:
    Label: "1"
    ContentProducer: 001191440300708461136T1XGW3
    ProduceID: 0078dcf006a297d188fa25ba29952721_027b29aacc5f11f1b307525400393706
    ReservedCode1: Dex55j4rg7k3XDYr6LDl0vvK/r05+1ZkHgAqviSZMHRgT3XhRgB91yFXEj1Ag9XIhIQsnDmdpIcwFev/VBI1aDahYMqcqC6U30QcyG/ITK9/pTuRgD2p+Vp+xC6RulfdBbIYzr24rQ1zdWNgGrfQiJMp4gSipFOearQnlZKVZT4L76uw7dVm0nyTiGk=
    ContentPropagator: 001191440300708461136T1XGW3
    PropagateID: 0078dcf006a297d188fa25ba29952721_027b29aacc5f11f1b307525400393706
    ReservedCode2: Dex55j4rg7k3XDYr6LDl0vvK/r05+1ZkHgAqviSZMHRgT3XhRgB91yFXEj1Ag9XIhIQsnDmdpIcwFev/VBI1aDahYMqcqC6U30QcyG/ITK9/pTuRgD2p+Vp+xC6RulfdBbIYzr24rQ1zdWNgGrfQiJMp4gSipFOearQnlZKVZT4L76uw7dVm0nyTiGk=
---

# CZN Wiki App v3.0.3 核心改动报告

- 版本：3.0.3（versionCode 303）
- 项目路径：czn-wiki-app/
- 编译命令：`JAVA_HOME=/Users/epsdesinger2/jdk-17/Contents/Home ./gradlew :app:compileDebugKotlin`
- 编译结果：**BUILD SUCCESSFUL**（仅历史遗留 warning，无 error）

---

## ① 区分拥有与收藏（UserCollectionEntity.favorite）

### 实体
`app/src/main/java/com/cznwiki/app/data/entity/Entities.kt`

```kotlin
data class UserCollectionEntity(
    @PrimaryKey val characterId: Int,
    val owned: Boolean = false,
    val favorite: Boolean = false,
    val constellation: Int = 0,
    val potential: Int = 0,
    val partnerId: Int? = null,
    val customTier: String = ""
)
```

### Room 迁移（v6 → v7）
`app/src/main/java/com/cznwiki/app/data/database/AppDatabase.kt`

```kotlin
// v6 -> v7：仅新增列，不破坏现有表
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `user_collection` ADD COLUMN `favorite` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `banners` ADD COLUMN `status` TEXT NOT NULL DEFAULT ''")
    }
}
// getInstance 中注册：
.addMigrations(MIGRATION_5_6, MIGRATION_6_7)
```

### DAO
`app/src/main/java/com/cznwiki/app/data/database/Daos.kt`（UserCollectionDao）

```kotlin
@Query("SELECT * FROM user_collection WHERE favorite = 1")
fun getFavoriteCharacters(): Flow<List<UserCollectionEntity>>

@Query("UPDATE user_collection SET favorite = :value WHERE characterId = :characterId")
suspend fun updateFavorite(characterId: Int, value: Boolean)
```

### ViewModel
`app/src/main/java/com/cznwiki/app/ui/viewmodel/ViewModels.kt`
- CollectionCharacterData 新增 `favorite: Boolean` 字段
- CollectionViewModel 新增 `favoriteCharacters` StateFlow（`getFavoriteCharacters()`）
- 新增 `updateFavorite(characterId, favorite)`：存在则 updateFavorite，不存在则 upsert（owned=false, favorite=true）
- 引入 `CollectionMode { FAVORITE, OWNED }`，`collectionWithCharacters` 按模式切换数据源

### 详情页 UI
`app/src/main/java/com/cznwiki/app/ui/screens/CharacterDetailScreen.kt`
- 原「收藏管理」区块 Switch 语义改为「已拥有」（`collectionStatus?.owned`）
- 新增独立「收藏」Switch（`collectionStatus?.favorite`，调用 `updateFavorite`）

### 图鉴收藏页
`app/src/main/java/com/cznwiki/app/ui/screens/CollectionScreen.kt`
- 增加 FilterChip 切换「收藏 / 已拥有」，空态文案按 mode 区分

### 本地快照
`app/src/main/java/com/cznwiki/app/data/LocalDataManager.kt`
- `UserModEntry` 新增 `favorite: Boolean? = null`
- `saveUserModification` 支持 `"favorite"` 字段

---

## ② 首页 T0 推荐角色区块 → 收藏角色区块

`app/src/main/java/com/cznwiki/app/ui/screens/HomeScreen.kt`

- 新增 `FavoriteItem(id, name, role, imageUrl, thumbUrl)` 数据包装
- LaunchedEffect 加载 `userCollectionDao().getFavoriteCharacters().first()`，逐条 join characters 表构建收藏列表
- 收藏为空时显示引导卡片：「还没有收藏角色，前往角色图鉴，点击“收藏”即可在首页展示」
- 非空时 LazyRow 渲染 `T0CharacterCard`（tag 改为「收藏」），点击跳角色详情
- `T0CharacterCard` 插图：优先 `imageUrl`，无图时用本地 `thumbUrl`（file:///android_asset/data/char_XX.png）兜底，placeholder/error 均为 `R.drawable.placeholder_portrait`

---

## ③ 修复卡池一览为空（BannerEntity.status）

### 实体
`app/src/main/java/com/cznwiki/app/data/entity/Entities.kt`

```kotlin
@SerializedName("status") val status: String = ""
```

banners.json 数据含 `status: current/history`，Gson 按字段映射入库。

### 首页当期卡池过滤（HomeScreen.kt）
```kotlin
currentBanners = allBanners.filter { (it.status == "current" || it.status == "future") && it.server == "Global" }
historyBanners = allBanners.filter { it.status == "history" && it.server == "Global" }.take(2)
```

### 卡池列表页（BannersScreen.kt）
```kotlin
currentBanners = db.bannerDao().getAllBannersSync().filter { it.status == "current" || it.status == "future" }
historyBanners = db.bannerDao().getAllBannersSync().filter { it.status == "history" }
```

---

## ④ 修复活动一览为空（EventEntity.status）

`app/src/main/java/com/cznwiki/app/ui/screens/EventsScreen.kt`、HomeScreen.kt

- EventEntity 核对确认已含 `status` 字段（JSON 含 active/ended）
- 首页/活动页过滤逻辑：`status != "ended" && (endDate.isEmpty() || endDate >= today)`，即未结束活动正常展示、已结束隐藏

---

## ⑤ 伙伴展示入口（PartnerScreen）

- `app/src/main/java/com/cznwiki/app/ui/screens/PartnerScreen.kt` 已存在：展示 partners 表数据（头像/中文名/职业/阵营/被动/自我意识）
- `app/src/main/java/com/cznwiki/app/ui/MainActivity.kt`：注册 `Screen.Partners` 路由，`HomeScreen` 调用传入 `onNavigateToPartners`
- HomeScreen.kt 快速入口新增「伙伴一览」卡片（`onClick = onNavigateToPartners`）

---

## ⑥ 版本号提升

| 文件 | version | version_code / versionName |
|---|---|---|
| version.json（根） | 3.0.3 | 303 / 3.0.3 |
| app/src/main/assets/version.json | 3.0.3 | 303 / 3.0.3 |
| app/src/main/assets/data/version.json | 3.0.3 | 303 / 3.0.3 |
| data/version.json | 3.0.3 | 303 / 3.0.3 |
| app/build.gradle.kts | — | versionCode = 303 / versionName = "3.0.3" |

---

## ⑦ 编译验证

命令：
```
JAVA_HOME=/Users/epsdesinger2/jdk-17/Contents/Home ./gradlew :app:compileDebugKotlin --console=plain
```

结果：**BUILD SUCCESSFUL in 11s**（16 actionable tasks，kspDebugKotlin + compileDebugKotlin 均通过；仅 HomeScreen/RemoteUpdateManager 若干历史遗留 warning，无 error）

---

## 附：本任务修复过程中发现的残留问题

- Entities.kt 中 `BannerEntity` 原缺失 `status` 字段、`UserCollectionEntity` 原缺失 `favorite` 字段（早期编辑未实际落盘），本次已补齐
- `AppDatabase` 原 version=7 但仅注册 MIGRATION_5_6，导致 Room schema 校验失败，本次新增并注册 MIGRATION_6_7
*（内容由AI生成，仅供参考）*
