package com.jinn.inputmethod

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 存量标签重算（[ClipboardDb.reclassifyAll]）的分页大小。
 *
 * 一页的密文串会同时驻留内存（base64 ≈ 明文的 4/3，再加解出的明文串，实测合计 2.33 倍），
 * 峰值按 [ClipboardStore.decryptWindowPeakBytes] 估算：50 条 ≈ 31.25MB（最坏情形），
 * 在 [ClipboardStore.DECRYPT_WINDOW_BUDGET_BYTES]（48MB）内，由 `ClipboardLimitsTest` 守卫。
 * 原值 200 条 ≈ 125MB（越界）；同量级的问题后来在**配置备份导出**那条路径上又出现过一次
 * （`ConfigBackupManager.CLIP_PAGE` 原值同为 200，已一并压回预算内，见 BUG.md L-102）。
 */
internal const val RECLASSIFY_PAGE = 50

/**
 * 条数裁剪的溢出量（纯函数，JVM 可直测）。
 *
 * 额度只按**非收藏**算：收藏是用户的显式保留，不占名额。若把收藏计入额度，收藏一旦达到上限，
 * 每次复制都会把非收藏（含刚写入的那条）全部删光 —— 用户看到「复制了，历史里没有」。
 */
internal fun trimOverflow(nonFavoriteCount: Int, maxItems: Int): Int =
    if (maxItems <= 0) 0 else (nonFavoriteCount - maxItems).coerceAtLeast(0)

/**
 * 剪贴板历史数据库。
 *
 * 存储策略：
 *  - 正文以 AES-256-GCM 密文入库（[ClipboardCrypto]），绝不落明文；
 *  - 来源 APP、时间、分类、收藏标记等元数据明文存储；
 *  - 超出数量上限时删除最旧的非收藏记录（容量裁剪不删收藏），
 *    数据库 + 内存缓存同步清理；
 *  - 全部操作走单例 + 后台线程，避免主线程 IO 与并发写冲突。
 *
 * 删除来源：用户主动删除 / 迁移去重（v4 一次性 `mergeDuplicates`）/ 容量裁剪 /
 * 凭据清理（[CredentialTrace] → `deleteByPlaintext` / `deleteByCleanedPlaintexts`）。
 * ⚠ 「有行无文件」的图片行**不再自动删**：`File.isFile` 在权限/IO 抖动时返回 false，
 * 而那条路径连收藏一起删（2026-11-14 `ClipboardImageFiles.deleteMissingRows`）。
 * ⚠ 库损坏时平台会删库重建，`SQLiteOpenHelper` 没有公开的 `onCorruption` 覆写点（API 34
 * 的 SDK 里该方法不可见），本类接管不了；唯一线索是 [onCreate] 打的那条「库新建」日志 ——
 * 它和「密钥失配」在界面上同形，排查时先看这里。
 * 容量裁剪见 [TRIM_PRIORITY]：条数与体积只动非收藏记录；
 * 收藏自身软上限是唯一例外 —— [trimFavorites] 按用户显式设置的
 * [ClipboardPrefs.favoriteMaxItems] / `favoriteMaxBytes` 淘汰最旧收藏（2026-10-26 确认）；
 * 字节口径文本 / 图片分账：`favoriteMaxBytes` 只管文本收藏，收藏图片按图片体积上限另算。
 * 不因内容性质（敏感与否）做任何判断或删除（v3 起已移除敏感字段）。
 *
 * 搜索：按需解密（查询所有条目 → 逐条解密过滤），不建明文全文索引，
 * 数据量 ≤9999 条时性能可接受，安全性优先。
 */
class ClipboardDb private constructor(context: Context) : SQLiteOpenHelper(
    context.applicationContext, DB_NAME, null, DB_VERSION
) {
    private val appContext = context.applicationContext

    /** 待跑回收的次数（BUG.md L-1248 / L-1257）：库里处于超限态时每次入库都会走到裁剪 */
    private val pendingGc = java.util.concurrent.atomic.AtomicInteger(0)

    override fun onCreate(db: SQLiteDatabase) {
        // 库是**新建**的：首次安装，或库损坏后平台删库重建（BUG.md L-260）。
        // 后一种情况下历史里最大 id 从 1 重来，而「凭据不留痕」的水位记的是旧库里的 id ⇒
        // 不清掉的话新 id 永远小于旧水位，「没有新条目才跳过」恒成立 ⇒ 该进程内凭据清理彻底失效，
        // 用户之后再复制 API Key 会明文留在历史里（面板可见、随备份导出）。首次安装时那张表本来
        // 就是空的，清一次无副作用。
        CredentialTrace.clearWatermarks()
        Diagnostics.i(TAG, "剪贴板库新建（首次安装或损坏后重建）：凭据清理水位已复位")
        db.execSQL(createTableSql())
        // 复合索引：分页 SQL 是 `ORDER BY created_at DESC, id DESC`（L-97 的 tie-breaker），
        // 索引必须同形，否则每次分页都要临时 B 树排序（BUG.md L-104）
        db.execSQL("CREATE INDEX idx_items_created ON $TABLE_ITEMS(created_at DESC, id DESC)")
        // content_hash 唯一索引原先只在升级路径（v4 / v5）里建，全新安装拿不到它：
        // 两条安装路径的 schema 必须一致，少了它，「同一内容不重复」就只剩 upsert 里
        // 的 findIdByHash 一处代码保证，库层本可以兜住；入库查找也会退化成全表扫描。
        db.execSQL("CREATE UNIQUE INDEX idx_items_hash ON $TABLE_ITEMS(content_hash)")
        // v7：密文总长的表达式索引，让 trimByByteBudget 的全表 SUM 退化成索引扫描（见 DB_VERSION 注释）
        db.execSQL(bytesIndexSql())
        // v8：内容类型索引 —— 图片行的全部查询（裁剪 / GC / 计数）都按 content_type 过滤，
        // 无索引时每次图片入库都要全表扫（见 DB_VERSION 注释）
        db.execSQL(contentTypeIndexSql())
    }

    /**
     * 降级：设备上的库版本**高于**本版本期望（用户装回旧 APK，BUG.md L-101）。
     *
     * 不覆写会命中平台默认实现，直接抛 `SQLiteException: Can't downgrade database from version X to Y`
     * ⇒ 库永远打不开，剪贴板面板 / 搜索 / 自动记录全部失效，而调用点大多有兜底（BackgroundIo 包装 +
     * 面板 runCatching）⇒ **不崩、只留日志**，比崩溃更难排查。
     *
     * 这里按「向前兼容」处理：只把 `user_version` 降回本版本认识的值，不动数据、不动表结构 ——
     * 前提是库层遵循「加列不删列」的演进口径（本文件历次迁移都是重建表后补齐列，没有删过用户数据列；
     * 多余的列对旧的列名显式查询无害）。代价要说清：① 更早的构建若依赖已不存在的列（如 v4 时代的
     * `is_private`），仍可能在查询时报「no such column」——那不是本函数能解决的；② 本次降级会留下
     * 一条 W 日志，便于排查「为什么历史里少了几条 / 面板空」这类问题。
     *
     * 刻意**不重建表 / 不清库**：降级安装多半是回滚排查，用户的历史仍在其中，清掉才是真的数据丢失。
     */
    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        Diagnostics.w(
            TAG,
            "库版本降级: $oldVersion -> $newVersion（装回了旧版 APK），仅回写 user_version，保留全部数据",
        )
        db.version = newVersion
    }

    /**
     * 版本链 v3→v8 的累加式迁移（版本常量与各版说明见 companion 的 [DB_VERSION]）。
     *
     * 老库一次升级会**顺序跑完所有**满足 `oldVersion < N` 的分支，不是只跑目标版本那一支。
     * 由此三条约束，改动前先确认：
     * ① 分支条件必须保持 `< N` 累加式；改成 `== N-1` 会让跨多版升级漏掉中间分支。
     * ② v3/v5 的 [rebuildKeepingData] 用新版建表 SQL（已含后续版本的列），
     *    一路升上来时后续 v6/v7/v8 分支再碰同名对象必须自带幂等门
     *    （`DROP IF EXISTS` / `IF NOT EXISTS` / [hasColumn]），否则 `duplicate column/index`
     *    会让整库打不开（各分支内已就地注记）。
     * ③ 升级终点 schema 必须与 [onCreate] 全新安装一致；新增版本时两处同步改。
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 3) {
            // v3：移除敏感内容功能。重建表去掉 is_sensitive / expire_at 列，
            // 既有记录全部迁移为长期保留（不再存在按内容性质的过期删除），
            // id 与收藏/隐私标记原样保留。
            // 搬哪些列由 [preservedColumns] 按旧表实况算（BUG.md L-1421），不写死清单。
            rebuildKeepingData(db)
            db.execSQL("CREATE INDEX idx_items_created ON $TABLE_ITEMS(created_at DESC)")
        }
        if (oldVersion < 4) {
            // v4：入库阶段去重。空 content_hash 先补成互不相同的 legacy 值（见 backfillBlankHashes）——
            // 否则多行空值会被判成同一内容、只留最新一条，静默删掉用户的不同内容。
            backfillBlankHashes(db)
            mergeDuplicates(db)
            db.execSQL("CREATE UNIQUE INDEX idx_items_hash ON $TABLE_ITEMS(content_hash)")
        }
        if (oldVersion < 5) {
            // v5：移除隐私功能（2026-09-16）。重建表去掉 is_private 列，其余内容原样保留。
            // 隐私标记本身被丢弃，该功能已整体移除，不做兼容。
            // ⚠ 列清单**不能**写死（BUG.md L-1421）：这里曾是一份 v5 时代的 9 列 `INSERT … SELECT`，
            // v8 加 `image_*` 后没同步 ⇒ 装回旧版 APK（`onDowngrade` 只回写版本号）再升回来时，
            // 图片行的尺寸 / 体积 / MIME 被建表默认值覆盖（历史页显示「尺寸读不出 · 0 KB」，
            // `image_bytes=0` 还让图片字节预算失真 —— 只按张数裁）。
            rebuildKeepingData(db)
            // 重建只搬列、不重算：旧表的空哈希到这里仍为空，建唯一索引前同样要补齐，
            // 否则多行空值会让建索引失败 —— 升级抛异常就是整库打不开
            backfillBlankHashes(db)
            db.execSQL("CREATE INDEX idx_items_created ON $TABLE_ITEMS(created_at DESC)")
            db.execSQL("CREATE UNIQUE INDEX idx_items_hash ON $TABLE_ITEMS(content_hash)")
        }
        if (oldVersion < 6) {
            // v6：索引升级成复合键（BUG.md L-104）。已装机库的同名索引只有 created_at 一列，
            // 而分页 SQL 从 L-97 起是 `ORDER BY created_at DESC, id DESC` ⇒ 不改索引就会
            // 每次分页多一棵临时 B 树（深翻页实测 ≈10×）。`DROP IF EXISTS` 兜住
            // 「v3/v5 重建分支刚建过旧形状」与「v4 及更早的库也走到这里」两种情形。
            db.execSQL("DROP INDEX IF EXISTS idx_items_created")
            db.execSQL("CREATE INDEX idx_items_created ON $TABLE_ITEMS(created_at DESC, id DESC)")
        }
        if (oldVersion < 7) {
            // v7：密文总长的表达式索引（见 DB_VERSION 注释）。`IF NOT EXISTS` 兜住
            // 「v3/v5 重建分支刚建过」与「旧库从未建过」两种情形
            db.execSQL(bytesIndexSql())
        }
        if (oldVersion < 8) {
            // v8：图片支持。四条元数据列全部带 NOT NULL DEFAULT，老行（全文本）天然合法，
            // 无需 backfill；配套建内容类型索引（见 DB_VERSION 注释）。
            // ⚠ 加列不删列：装回旧版 APK 时旧版按显式列名查询，新列被忽略（onDowngrade 只回写版本号）。
            // ⚠ 必须按**列是否存在**决定加不加：v3/v5 的重建分支用的是新版建表 SQL（已含 image_* 列），
            // 从那些版本一路升上来时列已存在，无条件 ALTER 会报 `duplicate column name` ⇒ 整库打不开。
            if (!hasColumn(db, "image_bytes")) {
                db.execSQL("ALTER TABLE $TABLE_ITEMS ADD COLUMN image_bytes INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE $TABLE_ITEMS ADD COLUMN image_w     INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE $TABLE_ITEMS ADD COLUMN image_h     INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE $TABLE_ITEMS ADD COLUMN image_mime  TEXT    NOT NULL DEFAULT ''")
            }
            db.execSQL(contentTypeIndexSql())
        }
    }

    /** 该表当前是否已有某列（v8 的加列分支用它兜住 v3/v5 重建路径，见那里的注释） */
    private fun hasColumn(db: SQLiteDatabase, name: String): Boolean =
        db.rawQuery("PRAGMA table_info($TABLE_ITEMS)", null).use { c ->
            val idx = c.getColumnIndex("name")
            while (c.moveToNext()) if (c.getString(idx) == name) return true
            false
        }

    /** 密文总长的表达式索引（v7 起；`onCreate` 与迁移分支共用同一句，避免两处写法漂移） */
    private fun bytesIndexSql(): String =
        "CREATE INDEX IF NOT EXISTS idx_items_bytes ON $TABLE_ITEMS(LENGTH(encrypted_content))"

    /**
     * 旧表实际有哪些列（重建分支据此决定搬哪些列，见 [preservedColumns]）。
     *
     * 只取 `name` 一列；顺序不用（SQL 的列序由 [preservedColumns] 决定），此处只当集合用。
     */
    private fun tableColumns(db: SQLiteDatabase, table: String): List<String> =
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            val idx = c.getColumnIndex("name")
            val out = ArrayList<String>()
            while (c.moveToNext()) out.add(c.getString(idx) ?: "")
            out
        }

    /**
     * 重建表并原样搬数据（v3 / v5 两个迁移分支共用，BUG.md L-1421）。
     *
     * 两处曾各写一份 9 列 `INSERT … SELECT`：v8 加图片列时只想着「新表有默认值」，没注意这条语句
     * **不搬就是不搬** ⇒ 降级再升级会把 `image_*` 全刷成默认值。合并成一处之后，列清单只由
     * [preservedColumns] 按旧表实况算，将来再加列也不会漏。
     */
    private fun rebuildKeepingData(db: SQLiteDatabase) {
        val old = "${TABLE_ITEMS}_old"
        db.execSQL("ALTER TABLE $TABLE_ITEMS RENAME TO $old")
        db.execSQL(createTableSql())
        val cols = preservedColumns(tableColumns(db, old))
        // 交集为空只可能来自「这张表不是我们的」（库文件被替换 / 表名撞车）。此时抛出去，
        // 让升级显式失败 —— 继续往下走会 DROP 掉旧表、把整库搬成 0 行。
        check(cols.isNotEmpty()) { "重建 ${TABLE_ITEMS}_old 时列交集为空" }
        // COALESCE 兜住旧表的 NULL：目标表这些列都是 NOT NULL，直接搬 NULL 会让 INSERT 失败、
        // 升级抛异常 —— 而 onUpgrade 整段在一个事务里，失败即每次启动重跑同一段必然失败的迁移，
        // 库从此永久打不开（2026-11-14）。
        // 各列兜底值与 createTableSql 的默认值一致；`id` 原样搬（PK，不可能为 NULL）。
        val nullDefaults = mapOf(
            "encrypted_content" to "''",
            "created_at" to "0",
            "content_type" to "'$CONTENT_TYPE_TEXT'",
            "source_package" to "''",
            "source_app_name" to "''",
            "content_hash" to "''",
            "category" to "'OTHER'",
            "is_favorite" to "0",
            "image_bytes" to "0",
            "image_w" to "0",
            "image_h" to "0",
            "image_mime" to "''",
        )
        val selectList = cols.joinToString(", ") { col ->
            nullDefaults[col]?.let { fallback -> "COALESCE($col, $fallback)" } ?: col
        }
        db.execSQL("INSERT INTO $TABLE_ITEMS (${cols.joinToString(", ")}) SELECT $selectList FROM $old")
        db.execSQL("DROP TABLE $old")
        // 修正自增序列：显式插入 id 后 sqlite_sequence 不自动更新，避免新插入 id 冲突
        db.execSQL(
            "UPDATE sqlite_sequence SET seq = (SELECT MAX(id) FROM $TABLE_ITEMS) " +
                "WHERE name = '$TABLE_ITEMS'"
        )
    }

    /** 内容类型索引（v8 起；同样 onCreate / 迁移共用一句） */
    private fun contentTypeIndexSql(): String =
        "CREATE INDEX IF NOT EXISTS idx_items_ctype ON $TABLE_ITEMS(content_type)"

    /**
     * 空 content_hash 兜底：补成 `legacy:<id>`。
     *
     * 早期版本的记录可能没有哈希（列默认 `''`，更早的表还可能留 NULL），而哈希算的是**明文**
     * 内容（[stableHash]）—— 空值不代表「同一内容」，只说明这一行没有哈希。让它参与
     * 「同 hash 即同内容」的去重（[mergeDuplicates]）或建唯一索引，会有两个后果：
     * 多行被判同一组、只留最新一条（静默删掉用户的不同内容）；或索引建不上、升级失败。
     * 补成互不相同的值后，这些行既不参与合并，也能安全建索引；后续入库的稳定哈希是
     * 64 位 hex，绝不会与 `legacy:` 前缀碰撞（入库查重因此不会误命中这些旧行）。
     */
    private fun backfillBlankHashes(db: SQLiteDatabase) {
        db.execSQL(
            "UPDATE $TABLE_ITEMS SET content_hash = '$LEGACY_HASH_PREFIX' || id " +
                "WHERE content_hash IS NULL OR content_hash = ''"
        )
    }

    /** 合并重复行：每组 content_hash 保留最新一条，收藏标记以「任一为 true」合并到保留行 */
    private fun mergeDuplicates(db: SQLiteDatabase) {
        val keepIds = HashMap<String, Long>()
        val favIds = HashMap<String, Boolean>()
        val dupIds = ArrayList<Long>()
        db.rawQuery(
            // `, id DESC` 与分页查询同因（BUG.md L-97）：同毫秒的行在「谁是最新一条」上没有确定序，
            // 去重时留哪一条就成了实现细节 ⇒ 用 id 兜成确定序（id 大 = 后插入 = 更新）
            "SELECT id, content_hash, is_favorite FROM $TABLE_ITEMS ORDER BY created_at DESC, id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val hash = c.getString(1)
                val fav = c.getInt(2) != 0
                if (!keepIds.containsKey(hash)) {
                    keepIds[hash] = id
                    favIds[hash] = fav
                } else {
                    if (fav) favIds[hash] = true
                    dupIds.add(id)
                }
            }
        }
        if (dupIds.isEmpty()) return
        db.beginTransaction()
        try {
            for ((hash, keepId) in keepIds) {
                val fav = favIds[hash] == true
                if (fav) {
                    val values = ContentValues().apply { put("is_favorite", 1) }
                    db.update(TABLE_ITEMS, values, "id = ?", arrayOf(keepId.toString()))
                }
            }
            for (id in dupIds) db.delete(TABLE_ITEMS, "id = ?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun createTableSql(): String =
        """
        CREATE TABLE $TABLE_ITEMS (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            encrypted_content TEXT NOT NULL,
            content_type TEXT NOT NULL DEFAULT 'text',
            created_at INTEGER NOT NULL,
            source_package TEXT NOT NULL DEFAULT '',
            source_app_name TEXT NOT NULL DEFAULT '',
            content_hash TEXT NOT NULL DEFAULT '',
            category TEXT NOT NULL DEFAULT 'OTHER',
            is_favorite INTEGER NOT NULL DEFAULT 0,
            image_bytes INTEGER NOT NULL DEFAULT 0,
            image_w INTEGER NOT NULL DEFAULT 0,
            image_h INTEGER NOT NULL DEFAULT 0,
            image_mime TEXT NOT NULL DEFAULT ''
        )
        """.trimIndent()

    /**
     * 图片条目的元数据。
     *
     * 全部字段都不敏感（尺寸 / 体积 / MIME / 哈希），明文列存储；真正的内容（像素）在
     * `filesDir/clipboard/<hex>.enc` 里加密保存，文件名由 [hash] 派生（见 [ClipboardImageFiles]）。
     *
     * 图片行的 `encrypted_content` 只存**占位密文**（加密后的 `img:<hex>` 串），其唯一作用是
     * 让行在「坏行自愈 / 可读性备忘」机制下与文本行同构 —— 读路径对图片行不解密。
     */
    data class ImageMeta(
        val hash: String,
        val width: Int,
        val height: Int,
        val bytes: Long,
        val mime: String,
    )

    /** 剪贴板历史条目（明文仅在读取时存在，不长期驻留） */
    data class Item(
        val id: Long,
        val content: String,      // 已解密明文（内存中）；图片行恒为空串（见 ImageMeta 注释）
        val contentType: String,
        val createdAt: Long,
        val sourcePackage: String,
        val sourceAppName: String,
        val contentHash: String,
        val category: String = "OTHER",   // URL / NUMBER / OTHER
        val isFavorite: Boolean = false,
        /** 图片行非空；文本行恒为 null。新字段带默认值：既有构造点（含测试）无需改动 */
        val image: ImageMeta? = null,
    )

    // ── 写入 ──

    /**
     * 本进程内已确认「该哈希对应的行密文可解」的备忘（BUG.md L-199）。
     *
     * 命中 `content_hash` 是重复复制**最常见**的路径，而为发现极少数坏行让每次都整行解密
     * （AES-GCM + base64，单条最大 256KB）不划算：验证过一次就不再验。
     * 只记「验证通过」这一个结论 —— 没验证过的行仍会真解一次，坏行的自愈机会不因备忘而消失
     * （BUG.md L-173）。写路径（自愈 / 插入）成功后登记，读路径解不开时撤销（见 [readItem]），
     * 备份恢复整批作废（见 [insertRestoredBatch]）。
     *
     * 并发：写路径在对象监视器内，[readItem] 可能跑在多个读线程上 ⇒ 用并发集合。
     * 它只是缓存，竞态的最坏结果是多解一次密。
     */
    private val verifiedReadable: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** 登记「可解」；超过上限整体清空（有界，避免长会话无限增长） */
    private fun rememberReadable(hash: String) {
        if (hash.isEmpty()) return
        if (verifiedReadable.size >= VERIFIED_MEMO_MAX) verifiedReadable.clear()
        verifiedReadable.add(hash)
    }

    /** 撤销备忘（读路径发现解不开 / 备份恢复批处理） */
    private fun forgetReadable(hash: String?) {
        if (!hash.isNullOrEmpty()) verifiedReadable.remove(hash)
    }

    /**
     * 单调递增的「现在」：`max(墙钟, 库中最大 created_at + 1)`。
     *
     * 只用于入库置顶（[upsert] / [upsertImage]）。墙钟会被用户改时间或网络对时往后拨，
     * 那时新行的 created_at 反而小于库里已有行 ⇒ 它排不到最前，还会被裁剪当成「最旧一条」
     * 优先删掉 —— 表现是「刚复制的内容立刻消失」，且极难归因（BUG.md L-1092）。
     */
    private fun monotonicNow(): Long {
        val wall = System.currentTimeMillis()
        val max = readableDatabase.rawQuery(
            "SELECT MAX(created_at) FROM $TABLE_ITEMS",
            null,
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        return maxOf(wall, max + 1)
    }

    /**
     * 入库去重写入（原子，@Synchronized 串行）：同一内容（content_hash 相同）已存在时
     * 只更新必要元数据并重新置顶（created_at=now），绝不产生重复记录；
     * 收藏标记是用户主动状态，重复复制时不覆盖。
     *
     * **坏行自愈**：命中哈希但那一行的密文已经解不开（Keystore 密钥变更 / 单行损坏）时，
     * 用本次的新内容重加密覆盖该行 —— 否则它会永远不可见、又继续占条数与字节配额，
     * 而重复复制本是唯一的恢复机会（BUG.md L-173）。试解本身有界：本进程验证过一次的行
     * 不再重复解密（见 [verifiedReadable]，BUG.md L-199）；没验证过的行仍会真解一次。
     *
     * 加密放在**判重之后**：去重只需要明文哈希，重复内容不必白做一次 AES-GCM + base64（BUG.md L-182）。
     * 不存在则插入，超上限裁剪最旧非收藏：这是单条入库的口径，插入后必裁一次。
     * 批量导入不走这里（它自己在块外裁，见 [upsertImportChunk] / BUG.md L-1226）。
     *
     * @return 条目 id（已存在的行或新插入的行）；内容为空 / 加密失败返回 -1。
     *   命中哈希但那一行已经不在了（外部改库、库文件被换）时落到插入路径重建，
     *   绝不把不存在的 id 当成功返回（BUG.md L-200）。
     */
    @Synchronized
    fun upsert(
        content: String,
        contentType: String = "text",
        sourcePackage: String,
        sourceAppName: String,
        maxItems: Int,
        // MEM-28①：分类只在**插入分支**算（null = 还没算）。同一段内容分类结果恒定（纯函数），
        // 重复复制（最常见路径）沿用库里那一行的值即可 —— 11 条正则 × 最多 8KB 的扫描不必每次做。
        category: String? = null,
        isFavorite: Boolean = false,
    ): Long = upsertRow(
        content, contentType, sourcePackage, sourceAppName,
        maxItems = maxItems,
        category = category,
        isFavorite = isFavorite,
    )

    /**
     * 文件导入专用成批入口（BUG.md L-1536）：一块行合成**一次提交**，逐条仍走 [upsertRow]。
     *
     * 为什么是「块事务 + 逐条语义」而不是备份导入那样的「纯插入批」：
     * 文件导入走的是 `upsert`，五条语义一条都不能丢 —— ①`findIdByHash` 判重；②命中即更新元数据并
     * **置顶**（`created_at = monotonicNow()`，L-1092 钳位）；③命中但密文解不开时坏行自愈（L-173）；
     * ④命中却更新 0 行时幽灵 id 兜底改插入（L-200）；⑤未命中才加密 + 分类 + 插入。
     * 这五条全是「逐条即时决策」，能省的只有提交开销 ⇒ 只把 `beginTransaction/endTransaction`
     * 提到块这一层，每条的处理顺序、事务内的读（`MAX(created_at)` / `findIdByHash` /
     * `decryptsById`）都仍在原处：同一连接在事务内看得见自己未提交的写入，
     * 于是每行的 `created_at` 依旧是「该行处理时刻」的单调值（逐行 +1），不是批末统一取一次。
     *
     * 为什么整块放在监视器内（与 [upsert] 同一把锁）：若在锁外开事务再逐条进 [upsert]，
     * 就出现「先拿连接、再拿监视器」的反向顺序 —— 另一线程此刻正持监视器等连接
     * （非 WAL 库的连接池只有一个连接）⇒ 死锁。保持一致顺序（监视器 → 连接）即可。
     * 代价是一块的处理时间占着锁：一块 [ClipboardFileImporter.IMPORT_CHUNK_ROWS] 条、约 180 ms。
     * ⚠ 与块级备份导入不同：那条路径把 `ClipboardCrypto.encrypt` 整块放在锁**外**
     * （[insertRestoredBatch] ②的取舍），这里做不到 —— 每行要不要加密取决于判重 / 自愈的逐行结果。
     * 实测这块持锁时间里约 3/4 是块内的 Keystore 加密（1.4 ms/条）与哈希（0.14 ms/条），不是 SQL；
     * 再压锁占用得先把加密挪出锁：要求「先判重、再只对未命中行加密」，而判重结果是逐行的，
     * 于是预加密会在重复导入（幂等重导是常态）上白做整份密文 —— 这一笔不在这里做。
     *
     * 不做整批一个事务：环境级失败（磁盘满 / 库损坏 / 提交失败）会让整批回滚，
     * 一条坏行毁掉一万行；块级最坏只丢当前这一块。块内某行写失败（加密失败 / 单条 SQL 失败）
     * 不影响同块其余行 —— `insert` 自己吞 `SQLException` 返回 -1。
     *
     * 整块回滚时 [verifiedReadable] 会残留本块已登记、但**没有提交**的哈希。可达后果只有一种：
     * 本块里刚被「坏行自愈」覆盖的行（备忘已登记）随整块一起回滚 ⇒ 那一行回到坏密文，而备忘仍说
     * 「可读」⇒ 下次复制命中时会跳过试解，少一次自愈机会。不丢数据：它在本块之前本就不可解，
     * 回滚只是让它保持原样；而备忘满 [VERIFIED_MEMO_MAX] 条即整体清空，进程重启同样失效，
     * 之后一次复制就会重新试解。
     * 另一条看似相关的路径不成立：备份恢复只要插进任何一行就整批 `verifiedReadable.clear()`
     * （[insertRestoredBatch] ③），所以「坏行经恢复进来」不会被备忘挡住。
     * 权衡后不做逐条 forget：触发要求开 / 提交阶段的环境级失败（磁盘满 / 库损坏），
     * 而在故障态下为一整块每行跑一次 SHA-256，换的只是这一条极端组合。
     * 留档：若将来真出现「导入失败后坏行不自愈」，先看这里。
     *
     * @return 与入参**同序**的 id；成功为该行 id，失败为 -1（整块回滚时全部 -1）
     */
    @Synchronized
    fun upsertImportChunk(
        texts: List<String>,
        sourcePackage: String,
        sourceAppName: String,
    ): LongArray {
        val out = LongArray(texts.size) { -1L }
        if (texts.isEmpty()) return out
        var began = false
        try {
            // 开事务本身也可能抛（磁盘满 / 库打不开）：所以它在 try 里，且下面按 began 决定收尾
            writableDatabase.beginTransaction()
            began = true
            for (i in texts.indices) {
                out[i] = upsertRow(
                    content = texts[i],
                    contentType = "text",
                    sourcePackage = sourcePackage,
                    sourceAppName = sourceAppName,
                    // 裁剪由调用方在块提交之后做（不在事务内）：块内裁会让删除与写入共享回滚域
                    maxItems = null,
                    category = null,
                    isFavorite = false,
                )
            }
            writableDatabase.setTransactionSuccessful()
        } catch (e: Exception) {
            // 整块回滚：按「这一块全失败」记账，绝不虚报进库数
            out.fill(-1L)
            Diagnostics.w(TAG, "导入分块写入失败，本块 ${texts.size} 条整块回滚: ${e.javaClass.simpleName}")
        } finally {
            if (began) {
                try {
                    writableDatabase.endTransaction()
                } catch (e: Exception) {
                    // 提交阶段才失败（磁盘满）：同样按未提交计
                    out.fill(-1L)
                    Diagnostics.w(TAG, "导入分块提交失败: ${e.javaClass.simpleName}")
                }
            }
        }
        return out
    }

    /**
     * [upsert] 的实现体：**只管一条**、不管事务边界。
     *
     * 事务由调用方决定：单条走隐式事务（[upsert]），文件导入把一块合成一次提交
     * （[upsertImportChunk]，BUG.md L-1536）。除事务边界外，两条路径的处理**逐字同源**。
     *
     * @param maxItems 非 null = 插入成功后按该条数上限裁一次（单条入库的既有行为）；
     *   null = 本次不裁（成批入口由调用方在块外裁，BUG.md L-1226）。
     */
    private fun upsertRow(
        content: String,
        contentType: String,
        sourcePackage: String,
        sourceAppName: String,
        maxItems: Int?,
        category: String?,
        isFavorite: Boolean,
    ): Long {
        // 判据取全仓同源的 hasVisibleContent：纯零宽 / BOM 等不可见形态在汇聚点一并拦下，
        // 避免采集侧拦住却被导入 / 恢复路径写进库。
        if (!content.hasVisibleContent()) return -1
        val hash = stableHash(content)
        val existingId = findIdByHash(hash)
        // 单调钳位（BUG.md L-1092）：置顶用的 created_at 取墙钟，系统时钟回拨（用户改时间 / 网络对时）
        // 会让刚复制的这条比库里旧的还小 —— 它既不再置顶，还会被裁剪当成「最旧一条」先删掉，
        // 用户看到的是「刚复制的内容没了」。取「现在」与「库里最大 +1」的较大者即可免疫。
        val now = monotonicNow()
        if (existingId != null) {
            // 试解只在「本进程还没验证过这一行」时做（BUG.md L-199）：命中哈希是重复复制
            // 最常见的路径，为发现极少数坏行让每次都整行解密不划算。没验证过的行仍会真解一次，
            // 所以坏行的自愈机会照旧（BUG.md L-173）。
            val unreadable = hash !in verifiedReadable && !decryptsById(existingId)
            val values = ContentValues()
            if (unreadable) {
                // 坏行自愈：用本次的新内容重加密覆盖，行 id 不变（BUG.md L-173）
                val reEncrypted = ClipboardCrypto.encrypt(content) ?: return -1
                values.put("encrypted_content", reEncrypted)
            }
            // 可解与否都要更新元数据 + 置顶；收藏标记是用户主动状态，不覆盖
            values.put("content_type", contentType)
            values.put("created_at", now)
            values.put("source_package", sourcePackage)
            values.put("source_app_name", sourceAppName)
            // 没显式给分类就不动这一列（判重命中 = 同内容已在库，值必然一致；重分类另走 reclassifyAll）
            if (category != null) values.put("category", category)
            val rows = writableDatabase.update(TABLE_ITEMS, values, "id = ?", arrayOf(existingId.toString()))
            if (rows > 0) {
                if (unreadable) {
                    Diagnostics.w(TAG, "重加密自愈: id=$existingId（原密文解不开，已用新内容覆盖）")
                }
                rememberReadable(hash)
                return existingId
            }
            // 命中哈希却一行未改 ⇒ 那一行已经不在库里。这时**不能**再 return existingId：
            // 它是幽灵 id —— 调用方只把 -1 当失败，会以为「已入库」而库里什么都没有（BUG.md L-200）。
            Diagnostics.w(TAG, "命中哈希但行已消失: id=$existingId，改走插入")
        }
        // 到这一步才加密：上面的判重分支不需要密文（BUG.md L-182）
        val encrypted = ClipboardCrypto.encrypt(content) ?: return -1
        // 也是到这一步才分类（MEM-28①）：判重命中走不到这里，重复复制就不必白跑 11 条正则
        val resolvedCategory = category ?: ClipboardClassifier.classify(content)
        val values = ContentValues().apply {
            put("encrypted_content", encrypted)
            put("content_type", contentType)
            put("created_at", now)
            put("source_package", sourcePackage)
            put("source_app_name", sourceAppName)
            put("content_hash", hash)
            put("category", resolvedCategory)
            put("is_favorite", if (isFavorite) 1 else 0)
        }
        val id = writableDatabase.insert(TABLE_ITEMS, null, values)
        if (id > 0) {
            // 刚写入的行当然可解：登记备忘，下一次同内容复制不必再试解（BUG.md L-199）
            rememberReadable(hash)
            // maxItems 非 null 才裁（单条入库的既有行为）；成批入口传 null，由调用方在块外裁
            if (maxItems != null) trimTo(maxItems, ClipboardPrefs.of(appContext).maxTotalBytes)
        }
        return id
    }

    /**
     * 图片入库（去重置顶语义与 [upsert] 一致，@Synchronized 串行）。
     *
     * 与文本路径的三处关键差异：
     *  - 正文不在列里：`encrypted_content` 只存**占位密文**（调用方加密好的 `img:<hex>` 串），
     *    真正的内容在 `filesDir/clipboard/<hex>.enc`（调用方写），本方法只维护列；
     *  - 不去试解既有行：图片行的可读性由文件决定、与 Keystore 状态无关，没有「坏行自愈」要判
     *    （文件层的自愈是调用方按同路径覆盖写）；
     *  - 占位密文与元数据列在命中与插入两条路径上都整组覆盖：重复复制即刷新（幂等）。
     *
     * @return 条目 id（既有行或新行）；入参非法 / 写库失败返回 -1
     */
    @Synchronized
    fun upsertImage(
        hash: String,
        placeholder: String,
        imageBytes: Long,
        width: Int,
        height: Int,
        mime: String,
        sourcePackage: String,
        sourceAppName: String,
    ): Long {
        if (hash.isEmpty() || placeholder.isEmpty()) return -1
        val values = ContentValues().apply {
            put("content_type", CONTENT_TYPE_IMAGE)
            put("encrypted_content", placeholder)
            // 与 upsert 同口径：时钟回拨时取「墙钟 / 库内最大+1」的较大者，否则新图会被当成最旧一条先裁掉
            put("created_at", monotonicNow())
            put("source_package", sourcePackage)
            put("source_app_name", sourceAppName)
            put("image_bytes", imageBytes)
            put("image_w", width)
            put("image_h", height)
            put("image_mime", mime)
        }
        val existingId = findIdByHash(hash)
        if (existingId != null) {
            // 收藏标记是用户主动状态，重复复制不覆盖（与文本 upsert 同一条不变量）
            val rows = writableDatabase.update(TABLE_ITEMS, values, "id = ?", arrayOf(existingId.toString()))
            if (rows > 0) return existingId
            // 命中哈希却一行未改 ⇒ 行已不在库里（外部改库 / 库被换）：落到插入路径重建（BUG.md L-200 同款）
            Diagnostics.w(TAG, "图片命中哈希但行已消失: id=$existingId，改走插入")
        }
        values.put("content_hash", hash)
        // 图片不进 URL/NUMBER 多标签体系（那是文本片段的分类，见 ClipboardClassifier）；
        // 图片恒 OTHER，查询侧按 content_type 维度过滤
        values.put("category", ClipboardClassifier.CATEGORY_OTHER)
        values.put("is_favorite", 0)
        val id = writableDatabase.insert(TABLE_ITEMS, null, values)
        if (id > 0) {
            val prefs = ClipboardPrefs.of(appContext)
            trimTo(prefs.maxItems, prefs.maxTotalBytes)
        }
        return id
    }

    /**
     * 全部图片行的哈希集（孤儿文件 GC 用；只读一列、不解密）。
     *
     * 走 `idx_items_ctype`（只扫图片行），常态几百条。
     */
    fun imageHashes(): Set<String> {
        val out = HashSet<String>()
        readableDatabase.rawQuery(
            "SELECT content_hash FROM $TABLE_ITEMS WHERE content_type = ?",
            arrayOf(CONTENT_TYPE_IMAGE),
        ).use { c ->
            while (c.moveToNext()) {
                val h = c.getString(0)
                if (!h.isNullOrEmpty()) out.add(h)
            }
        }
        return out
    }

    /** 全部图片行的 (id, hash)（「有行无文件」死行清理用） */
    fun imageRows(): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>()
        readableDatabase.rawQuery(
            "SELECT id, content_hash FROM $TABLE_ITEMS WHERE content_type = ?",
            arrayOf(CONTENT_TYPE_IMAGE),
        ).use { c ->
            while (c.moveToNext()) out.add(c.getLong(0) to (c.getString(1) ?: ""))
        }
        return out
    }

    /**
     * 该行的密文现在还能解开吗（坏行自愈的前置判据，BUG.md L-173）。
     *
     * 解不开或行已不在都返回 false，两种原因由**调用方**区分：解不开 ⇒ 用新内容重加密覆盖（自愈）；
     * 行已不在 ⇒ `update` 影响 0 行，落到插入路径重建，不返回那一行的 id（幽灵 id，BUG.md L-200）。
     */
    private fun decryptsById(id: Long): Boolean {
        val c = readableDatabase.rawQuery(
            "SELECT encrypted_content FROM $TABLE_ITEMS WHERE id = ? LIMIT 1",
            arrayOf(id.toString()),
        )
        return c.use {
            if (!it.moveToFirst()) return@use false
            val enc = it.getString(0) ?: return@use false
            ClipboardCrypto.decrypt(enc) != null
        }
    }

    /**
     * 按内容哈希查已存在的记录 id（入库去重用）。
     *
     * 对外可见：采集侧要区分「本次新建行」与「既有行」—— 失败清理只在新建时删文件，
     * 既有行的文件删掉会让那条已入库的图彻底失效（有行无文件）。
     */
    internal fun findIdByHash(hash: String): Long? =
        readableDatabase.rawQuery(
            "SELECT id FROM $TABLE_ITEMS WHERE content_hash = ? LIMIT 1",
            arrayOf(hash)
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }

    /**
     * 删除单条；返回是否真正删除。
     * 用可写库：getReadableDatabase 在磁盘满等异常场景会退回只读句柄，删除会静默失败。
     *
     * 写路径统一监视器（BUG-04）：本类此前只有 [upsert] 与批量恢复写入同步，其余写方法
     * 各自「读一遍再改」（按条数 / 体积裁剪、按明文匹配删、收藏上限淘汰）—— 并发于入库时
     * 会删掉刚插入的行、或在同一份预算上各算一次。所有改动行集的方法与入库共用同一把锁。
     * （[reclassifyAll] 不长持锁：它的每条 UPDATE 自身原子，且整趟是全库解密级的秒级任务，
     * 持锁会把用户此刻的复制保存一起拖住。）
     */
    @Synchronized
    fun delete(id: Long): Boolean =
        writableDatabase.delete(TABLE_ITEMS, "id = ?", arrayOf(id.toString())) > 0

    /**
     * 删除全部历史：收藏是受保护条目，清空只删除非收藏记录。
     *
     * 不提供「连收藏一起删」的档位（2026-11-14 撤回）：历史「读不出」只是本次解密的结果，
     * 不代表密钥永久丢失（CE 解锁窗口 / Keystore 抖动 / 竞态都能造成同一形态）。用它去开一把
     * 「全库删除」的锁，会把用户仅剩的、仍有抢救可能的密文一次删光，且随后 `gc` 连图片文件
     * 一起收 —— 不可逆。宁可留着一个读不出的库等后续版本处理。
     *
     * ⚠ 调用方必须紧跟一次图片文件回收（`ClipboardImageFiles.gc`）：本层只管行、不碰文件。
     * 漏了就会留下「列表里已删、密文还在盘上」的孤儿文件，
     * 而且要等下一次启动 gc 才收。
     * @return 删除的条数
     */
    // 写路径统一监视器：说明见 delete 上方那段（BUG-04）
    @Synchronized
    fun deleteAll(): Int {
        val deleted = writableDatabase.delete(TABLE_ITEMS, "is_favorite = 0", null)
        // 清空此前零日志：库里几百行一夜消失时，事后无法判断是用户清空还是数据丢失（本次事故即如此）
        Diagnostics.i(TAG, "清空历史: 删除 $deleted 行（收藏保留 ${count(null, favoritesOnly = true)} 行）")
        return deleted
    }

    /**
     * 按**明文内容**删除历史条目（「凭据不留痕」，2026-09-30 加固防泄露）。
     *
     * 背景：用户从密码管理器 / 云控制台复制 API Key 的那一刻，本应用的剪贴板监听已经把那条内容
     * 采集入库 —— 库里虽是密文，但剪贴板面板里明文可见，还会随配置备份整体导出。
     * 凭据设置页在保存后会调用本方法把它从历史里抹掉。
     *
     * 口径：哈希命中即删（与入库去重同一个 [stableHash]）；**收藏条目不删**（用户明确标记要留的）；
     * 内容为空返回 0。调用方应放到后台线程（有 DB 写）。
     *
     * @return 删除条数（0 = 历史里没有这条）
     */
    // 写路径统一监视器：说明见 delete 上方那段（BUG-04）
    @Synchronized
    fun deleteByPlaintext(text: String): Int {
        if (text.isEmpty()) return 0
        return writableDatabase.delete(
            TABLE_ITEMS,
            "content_hash = ? AND is_favorite = 0",
            arrayOf(stableHash(text)),
        )
    }

    /**
     * 按**清洗后相等**删除历史条目（「凭据不留痕」的补强，2026-10-01 修复 L-239）。
     *
     * 为什么不能只靠 [deleteByPlaintext]：用户从网页 / 控制台复制的 Key 常带不可见字符
     * （NBSP / ZWSP / BOM），监听采集入库的是**那份原文**；而凭据保存进 Prefs 时会先经
     * `cleanCredential()` 剥掉杂质 —— 两端形态不同，精确哈希必然对不上，一条都删不掉，
     * Key 就留在面板里（明文可见）并随备份导出。而这恰好是本功能要覆盖的场景。
     *
     * 口径：只删**未收藏**、且「剥掉不可见字符并 trim 后」与目标相等的条目。比精确哈希宽松
     * 一档，代价是可能连带删掉「只差不可见字符」的同内容条目 —— 那正是要清理的东西。
     * 有 DB 读 + 解密，调用方放在后台线程（与 [deleteByPlaintext] 同一处调用）。
     *
     * @return 删除条数（0 = 历史里没有等价条目）
     */
    // 读 + 全表解密**不持**写监视器（与 reclassifyAll 同口径，BUG.md L-1361）：大历史下这是秒级
    // 全表解密，持锁会把用户此刻的复制 / 粘贴 / 裁剪 / 删除一起阻塞。只有「按 id 删除」那段进锁。
    fun deleteByCleanedPlaintexts(targets: Collection<String>): Int {
        val wanted = targets
            .mapNotNull { it.cleanCredential().takeIf { s -> s.isNotEmpty() } }
            .toHashSet()
        if (wanted.isEmpty()) return 0
        val ids = ArrayList<Long>()
        readableDatabase.query(
            TABLE_ITEMS,
            arrayOf("id", "encrypted_content"),
            "is_favorite = 0",
            null,
            null,
            null,
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val plain = ClipboardCrypto.decrypt(c.getString(1)) ?: continue
                if (plain.cleanCredential() in wanted) ids.add(c.getLong(0))
            }
        }
        if (ids.isEmpty()) return 0
        return synchronized(this) {
            var removed = 0
            writableDatabase.beginTransaction()
            try {
                for (id in ids) {
                    removed += writableDatabase.delete(
                        TABLE_ITEMS,
                        "id = ? AND is_favorite = 0",
                        arrayOf(id.toString()),
                    )
                }
                writableDatabase.setTransactionSuccessful()
            } finally {
                writableDatabase.endTransaction()
            }
            removed
        }
    }

    /**
     * 目标明文 → **仍因收藏被保留**的等价条目数（2026-10-04，L-592）。
     *
     * 为什么要单独问一次：上面两个删除接口都带 `is_favorite = 0`（收藏是用户明确要留的），
     * 于是「删了 0 条」有两种含义 —— 「历史里没有」与「有、但被收藏保护」。调用方原本分不出来，
     * 把第二种也当成「已清干净」并推进水位 ⇒ 该凭据在本进程内**永不重扫**，Key 明文长期留在
     * 面板里（可列、可搜索、一键粘贴）并随配置备份明文外发，而日志只说「本次清理无需删除」。
     *
     * 只扫收藏行（用户手工标记的几条），一次遍历判定全部目标；判据与清洗遍同源
     * （`cleanCredential()` 后相等 —— 它是精确相等的超集）。
     *
     * @return 清洗后的目标值 → 保留条数；没有保留的键不出现在结果里
     */
    fun favoriteKeptCounts(targets: Collection<String>): Map<String, Int> {
        val wanted = targets.mapNotNull { it.cleanCredential().takeIf { s -> s.isNotEmpty() } }.toHashSet()
        if (wanted.isEmpty()) return emptyMap()
        val kept = HashMap<String, Int>()
        readableDatabase.query(
            TABLE_ITEMS,
            arrayOf("encrypted_content"),
            "is_favorite = 1 AND content_type = ?",
            arrayOf(CONTENT_TYPE_TEXT),
            null,
            null,
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val plain = ClipboardCrypto.decrypt(c.getString(0)) ?: continue
                val cleaned = plain.cleanCredential()
                if (cleaned in wanted) kept[cleaned] = (kept[cleaned] ?: 0) + 1
            }
        }
        return kept
    }

    /**
     * 当前历史里最大的条目 id（0 = 空表）。
     *
     * 「凭据不留痕」用它判断「上次清理之后历史里是否又出现了新条目」：有新条目就重扫，
     * 没有就跳过 —— 既收敛，又不会漏掉用户**再次复制**的同一个 Key（2026-10-01，L-254）。
     */
    fun maxItemId(): Long =
        readableDatabase.rawQuery("SELECT MAX(id) FROM $TABLE_ITEMS", null).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }

    /** 更新收藏状态 */
    // 写路径统一监视器：说明见 delete 上方那段（BUG-04）
    @Synchronized
    fun setFavorite(id: Long, favorite: Boolean): Boolean {
        val values = ContentValues().apply { put("is_favorite", if (favorite) 1 else 0) }
        return writableDatabase.update(TABLE_ITEMS, values, "id = ?", arrayOf(id.toString())) > 0
    }

    /**
     * 裁剪历史：收藏软上限（[trimFavorites]）→ 条数（[trimByCount]）→
     * 体积（[trimByByteBudget]）→ 图片预算（[trimImages]，张数 / 字节任一超限）。
     *
     * 收藏软上限排第一：它是唯一能从「受保护行」释放额度的通道。
     * 文本两条只统计与淘汰**文本**行；图片行由 [trimImages] 单独管（预算完全分离）。
     * 裁剪优先级：只取非收藏的最旧记录（见 [TRIM_PRIORITY]）。
     * 任一维度剩的全是收藏、删不到目标时即停止 —— 宁可超出上限，
     * 也不删用户明确标记保留的内容。
     *
     * ⚠ 唯一的例外是 [trimFavorites]：收藏**自身**的软上限（用户显式设置，见
     * [ClipboardPrefs.favoriteMaxItems]）超限时会淘汰最旧收藏 —— 那不是总预算的溢出，
     * 而是用户对「收藏能留多少」的直接约定，两条不变量不冲突。
     *
     * ⚠ `maxTotalBytes` **故意不给默认值**：曾只传条数，体积按 `DEFAULT_MAX_TOTAL_BYTES`
     * （100MB）裁，而该值恰好等于出厂默认 ⇒ 只在用户改过体积上限时才暴露（设 500MB 的库被砍到
     * 100MB，旧历史静默消失）。不给默认值，漏传即编译错误，比留一个「恰好对」的默认值可靠。
     */
    // 写路径统一监视器：说明见 delete 上方那段（BUG-04）
    @Synchronized
    fun trimTo(maxItems: Int, maxTotalBytes: Long) {
        // 收藏软上限排第一：它是唯一能从「受保护行」释放额度的通道。排在字节裁剪之后时，
        // 用户刚调小总字节上限的那一次，收藏仍按旧的 25% 占用 ⇒ 字节裁剪会把非收藏
        // （含刚写入的那条）删光（2026-11-14）。
        val favImages = trimFavorites()
        trimByCount(maxItems)
        trimByByteBudget(maxTotalBytes)
        // 判据是这一趟实删的图片行数，两条淘汰路径都算：
        //  - [trimImages] 只淘汰非收藏图片，交回实删数；
        //  - [trimFavorites] 按收藏软上限淘汰最旧收藏，候选里可能含收藏**图片**行，它同样只交回
        //    「实删的图片行数」（文本收藏不计）—— 只统计前者时那批 `.enc`/`.thumb` 就成了孤儿，
        //    要等下一次进程启动的 gc 才收（BUG.md L-1464）。
        // 仍然只认图片行：收藏淘汰多半删的是文本收藏、一个孤儿都不产生；按「本次删没删收藏」
        // 当判据，会让每次入库（采集 / 粘贴 / 导入）都可能跑一轮完整 gc（BUG.md L-1248）。
        if (trimImages() + favImages > 0) scheduleImageGc()
    }

    /**
     * 裁剪删掉图片行后的孤儿回收（BUG.md L-1229 / L-1248 / L-1257）：跳出写锁、异步跑、按计数合并。
     *
     * 不在这里直接 `gc`：本方法由裁剪调用，而裁剪处在 `@Synchronized` 内，gc 要遍历图片目录 +
     * 取全量图片行哈希，在写锁内做磁盘 IO 会把采集与粘贴一起堵住。用**待回收计数**而不是布尔开关：
     * gc 跑的同时又删了图片行时，那次调度会累加计数，跑完再判一次 —— 布尔开关会把这一批孤儿
     * 漏到下一次入库才收。
     */
    private fun scheduleImageGc() {
        if (pendingGc.incrementAndGet() > 1) return  // 已有在跑：只记一笔，由在跑的那轮续跑
        BackgroundIo.runLong {
            // 先清零再跑：跑的过程中若有新删除，计数又被抬起，循环再来一轮
            while (pendingGc.getAndSet(0) > 0) {
                val reclaimed = ClipboardImageFiles.gc(
                    appContext, this, ClipboardImageFiles.DELETE_GC_PROTECT_MS,
                )
                if (reclaimed > 0) Diagnostics.i(TAG, "裁剪后回收孤儿文件: $reclaimed 个")
            }
        }
    }

    /**
     * 图片预算裁剪：张数 / 字节任一超限即淘汰最旧的非收藏图片（用户可调，见 [ClipboardPrefs]）。
     *
     * 与文本预算**完全分离**（实施计划 §2.4）：文本的条数/字节只统计与裁剪文本行
     * （见 [trimByCount] / [trimByByteBudget]），图片同理只统计自己 —— 否则「复制几张图」
     * 会把文本历史挤空，或反过来图片被文本预算连带删掉。
     *
     * 图片行常态只有几百条，直接全取（不像文本那条 hot path 需要先算总量短路）。
     * 走 `idx_items_ctype`（只扫图片行）。
     */
    private fun trimImages(): Int {
        val prefs = ClipboardPrefs.of(appContext)
        val rows = ArrayList<ClipboardRowSize>()
        readableDatabase.rawQuery(
            "SELECT id, image_bytes, is_favorite FROM $TABLE_ITEMS WHERE content_type = ? " +
                "ORDER BY created_at ASC, id ASC",   // 最旧在前：淘汰顺序即此序（id 兜序，同毫秒也确定 —— BUG.md L-1093）
            arrayOf(CONTENT_TYPE_IMAGE),
        ).use { c ->
            while (c.moveToNext()) {
                rows.add(ClipboardRowSize(c.getLong(0), c.getLong(1), c.getInt(2) != 0, image = true))
            }
        }
        val ids = imageOverflowIds(rows, prefs.imageMaxItems, prefs.imageMaxBytes)
        if (ids.isEmpty()) {
            // 收藏自身越过图片字节预算：可删条目已尽 ⇒ 库会长期停在预算之上。
            // 与文本侧 trimByByteBudget 同口径留痕，否则「图片一直删不掉」既看不到现象也看不到原因。
            // 收藏图片的字节已由前一步 trimFavorites 按同一预算压过，这里多半只剩并发取消/收藏的瞬态。
            val favBytes = rows.filter { it.favorite }.sumOf { it.bytes }
            if (prefs.imageMaxBytes > 0 && favBytes > prefs.imageMaxBytes) {
                Diagnostics.w(
                    TAG,
                    "图片字节裁剪停手: 可删条目已尽（收藏不计淘汰），收藏 ${favBytes / 1024 / 1024}MB " +
                        "仍超预算 ${prefs.imageMaxBytes / 1024 / 1024}MB",
                )
            }
            return 0
        }
        val deleted = deleteNonFavoriteByIds(ids)
        // 报**实删**条数（候选集是快照，这几毫秒里用户可能已取消收藏）
        Diagnostics.i(TAG, "按图片预算裁剪: 删除 $deleted 条非收藏图片")
        return deleted
    }

    /**
     * 收藏软上限：条数 / 字节任一超限即淘汰**最旧**收藏（用户可调，见 [ClipboardPrefs]）。
     *
     * 字节分两本账（见 [favoriteOverflowIds]）：文本收藏对 [ClipboardPrefs.favoriteMaxBytes]，
     * 收藏图片对 `min(图片总预算, 收藏上限)`——只按图片总预算时，默认 200MB 的图片账远宽于
     * 25MB 的文本账，收藏几张照片仍会把文本收藏挤空。早先两类合算一个文本预算 ⇒ 收藏几张照片
     * （单张可达 20MB，默认收藏体积 25MB）后随便复制一条文本，就按最旧顺序把全部文本收藏删光 ——
     * 文本行每条只释放几百字节，删到最后也落不回预算，而 README 承诺图片与文本容量各自独立。
     *
     * ⚠ 删除必须走含收藏的删除入口，**不能**用普通裁剪入口 [deleteNonFavoriteByIds]：
     * 后者的 SQL 固定带 `is_favorite = 0`，用它删收藏一行都删不掉，而日志却按候选集报
     * 「删除最旧收藏 N 条」⇒ 功能静默失效 + 日志谎报（2026-10-06 由守卫钉住）。
     *
     * @return **实删的图片行数**（不是总删除数）：图库密文按行回收，[trimTo] 用它决定是否调度
     *         孤儿 GC（BUG.md L-1464）。文本收藏被淘汰不产生任何孤儿文件，不该算进这个数 ——
     *         否则「收藏常年超限」的库里每次入库都会跑一轮完整 gc（BUG.md L-1248）。
     */
    private fun trimFavorites(): Int {
        val prefs = ClipboardPrefs.of(appContext)
        val maxItems = prefs.favoriteMaxItems
        val maxBytes = prefs.favoriteMaxBytes
        // 图片账不能宽于收藏总账：`favoriteMaxBytes` 已按「总量 / 4」收口，再与图片预算取小
        val maxImageBytes = minOf(prefs.imageMaxBytes, prefs.favoriteMaxBytes)
        // 入库热路径：先聚合判超限，未超限直接短路，省收藏行回传与 ClipboardRowSize 分配。
        // 判据与 favoriteOverflowIds 同源：COUNT 对齐行数，两条 SUM(CASE) 分别对齐文本 / 图片字节和。
        readableDatabase.rawQuery(
            "SELECT COUNT(*), " +
                "COALESCE(SUM(CASE WHEN content_type = ? THEN 0 ELSE LENGTH(encrypted_content) END), 0), " +
                "COALESCE(SUM(CASE WHEN content_type = ? THEN image_bytes ELSE 0 END), 0) " +
                "FROM $TABLE_ITEMS WHERE is_favorite = 1",
            arrayOf(CONTENT_TYPE_IMAGE, CONTENT_TYPE_IMAGE),
        ).use { c ->
            if (!c.moveToFirst()) return 0
            val favCount = c.getLong(0)
            val textBytes = c.getLong(1)
            val imageBytes = c.getLong(2)
            val itemCap = if (maxItems > 0) maxItems.toLong() else favCount
            val textCap = if (maxBytes > 0) maxBytes else Long.MAX_VALUE
            val imageCap = if (maxImageBytes > 0) maxImageBytes else Long.MAX_VALUE
            if (favCount <= itemCap && textBytes <= textCap && imageBytes <= imageCap) return 0
        }
        val favRows = ArrayList<ClipboardRowSize>()
        // 字节口径：图片行按真实体积（image_bytes）算，文本行按密文长度 —— 否则一张收藏图
        // 只占 ~百字节（占位密文），图片那本账形同虚设。收藏行只有几条~千条量级，CASE 无性能顾虑。
        // content_type 一并取回：纯函数据此分账，删完之后也就查不到「哪些候选是图片行」了（实删记账要用）
        readableDatabase.rawQuery(
            "SELECT id, CASE WHEN content_type = ? THEN image_bytes " +
                "ELSE LENGTH(encrypted_content) END, content_type FROM $TABLE_ITEMS WHERE is_favorite = 1 " +
                "ORDER BY created_at ASC, id ASC",
            arrayOf(CONTENT_TYPE_IMAGE),
        ).use { c ->
            while (c.moveToNext()) {
                favRows.add(
                    ClipboardRowSize(
                        c.getLong(0), c.getLong(1), favorite = true,
                        image = c.getString(2) == CONTENT_TYPE_IMAGE,
                    )
                )
            }
        }
        val ids = favoriteOverflowIds(favRows, maxItems, maxBytes, maxImageBytes)
        if (ids.isEmpty()) return 0
        // 按**实际删除行数**记账：候选集是快照，这几毫秒里用户可能已取消收藏或删除该行
        val (deleted, imagesDeleted) = deleteAnyCountingImages(ids, favRows)
        Diagnostics.i(TAG, "收藏软上限淘汰: 候选 ${ids.size} 条，实删 $deleted 条（其中图片 $imagesDeleted 条）")
        return imagesDeleted
    }

    /**
     * 按条数裁剪：只统计与删除**非收藏的文本**行（图片有独立张数上限，见 [trimImages]）。
     *
     * 额度必须按非收藏计（2026-11-14）：原先统计含收藏、候选却只取非收藏 ⇒ 收藏占满
     * 上限时 `overflow` ≥ 非收藏总数，一次复制就把全部非收藏文本行（含刚写入的那条）删光，
     * 用户看到的是「复制了，历史里没有」，且**没有任何日志**。
     */
    private fun trimByCount(maxItems: Int) {
        if (maxItems <= 0) return
        val nonFavorite = countByContentType(CONTENT_TYPE_TEXT, TRIM_PRIORITY.first())
        val overflow = trimOverflow(nonFavorite, maxItems)
        if (overflow <= 0) return

        // 按优先级分轮取证：先删最旧的非收藏记录
        val ids = ArrayList<Long>(overflow)
        for (where in TRIM_PRIORITY) {
            if (ids.size >= overflow) break
            val need = overflow - ids.size
            readableDatabase.rawQuery(
                "SELECT id FROM $TABLE_ITEMS WHERE $where AND content_type = ? " +
                    "ORDER BY created_at ASC, id ASC LIMIT $need",
                arrayOf(CONTENT_TYPE_TEXT),
            ).use { c -> while (c.moveToNext()) ids.add(c.getLong(0)) }
        }
        if (ids.isEmpty()) return // 剩余全是收藏，不裁剪
        val deleted = deleteNonFavoriteByIds(ids)
        Diagnostics.i(
            TAG,
            "按条数裁剪: 候选 ${ids.size} 条，实删 $deleted 条（非收藏文本 $nonFavorite > 上限 $maxItems）",
        )
    }

    /** 按类型计数（图片的条数/字节预算与文本分离，各自只统计自己那一类） */
    private fun countByContentType(type: String, predicate: String? = null): Int =
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_ITEMS WHERE content_type = ?" +
                (predicate?.let { " AND $it" } ?: ""),
            arrayOf(type),
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    /**
     * 按总体积裁剪：密文总量超过 [maxTotalBytes] 时，从最旧的非收藏记录开始删，直到落回预算内。
     *
     * 体积按 `LENGTH(encrypted_content)`，该列是 base64（纯 ASCII），字符数即字节数，
     * 单条 SQL 就能算出总量与逐条大小，无需解密、无需把正文读进内存。
     * 收藏计入总量但不参与淘汰（与 [TRIM_PRIORITY] 同一条原则）：若收藏本身就超预算，只能停手。
     */
    private fun trimByByteBudget(maxTotalBytes: Long) {
        if (maxTotalBytes <= 0) return
        // 先算总量再决定要不要细化：不超时直接返回，避免每次复制都把全表行拉到 Java 侧
        // （本方法是每次入库都走的 hot path，行数是 O(n)）。
        // 这一句由 v7 的表达式索引兜着：走覆盖索引扫描（只读长度，不读内容页），
        // 实测 2 万行从 17.55ms 降到 1.18ms（见 DB_VERSION 注释）。
        // ⚠ 这一句**故意不加** `WHERE content_type = 'text'`：加了它 SQLite 会改走 idx_items_ctype
        // 再逐行读内容页算长度，v7 那条覆盖索引就作废了（17.55ms 级）。图片行的 encrypted_content
        // 只是 ~百字节的占位密文，计进总量可忽略；真正的图片体积在 image_bytes 列、由 trimImages 管，
        // 下面的候选集把图片行跳过（不参与文本淘汰）。
        val total = readableDatabase.rawQuery(
            "SELECT SUM(LENGTH(encrypted_content)) FROM $TABLE_ITEMS", null
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        if (total <= maxTotalBytes) return
        val rows = ArrayList<ClipboardRowSize>()
        readableDatabase.rawQuery(
            "SELECT id, LENGTH(encrypted_content), is_favorite, content_type FROM $TABLE_ITEMS " +
                "ORDER BY created_at ASC, id ASC",   // 最旧在前：淘汰顺序即此序（id 兜序，同毫秒也确定 —— BUG.md L-1093）
            null
        ).use { c ->
            while (c.moveToNext()) {
                rows.add(
                    ClipboardRowSize(
                        c.getLong(0), c.getLong(1), c.getInt(2) != 0,
                        image = c.getString(3) == CONTENT_TYPE_IMAGE,
                    )
                )
            }
        }
        val ids = overflowIdsForByteBudget(rows, maxTotalBytes)
        if (ids.isEmpty()) {
            // 可删的只剩收藏（收藏计入总量但不参与淘汰）⇒ 库会长期停在预算之上。
            // 这种情况原先一条日志都没有：出问题时既看不到现象也看不到原因（2026-09-30）
            Diagnostics.w(
                TAG,
                "按体积裁剪停手: 可删条目已尽（收藏不计淘汰），当前 ${total / 1024 / 1024}MB " +
                    "仍超预算 ${maxTotalBytes / 1024 / 1024}MB",
            )
            return
        }
        deleteNonFavoriteByIds(ids)
        Diagnostics.i(TAG, "按体积裁剪: 删除 ${ids.size} 条非收藏记录（预算 ${maxTotalBytes / 1024 / 1024}MB）")
    }

    /**
     * 批量删除（单事务）；**只删非收藏**（`is_favorite = 0`）。
     *
     * 名字把约束写进调用点：要删收藏走 [deleteAnyByIds]，误用本方法会静默删 0 行。
     */
    private fun deleteNonFavoriteByIds(ids: List<Long>): Int {
        if (ids.isEmpty()) return 0
        var deleted = 0
        writableDatabase.beginTransaction()
        try {
            // 条件里再判一次收藏（2026-09-30）：候选集是按快照算的，用户在这几毫秒里把某条
            // 标成收藏后，原写法仍会把它删掉 —— 而「收藏不参与裁剪」是本模块的不变量。少删一条无害
            // （下次入库会重新评估），删错一条则不可恢复。
            // 分批一次的 DELETE：变量上限 999，块取 400（与 countPresent 同值）。收藏闸仍在 SQL 里，
            // 整批仍在同一事务内，任一块抛错整体回滚。
            for (chunk in ids.chunked(400)) {
                val marks = chunk.joinToString(",") { "?" }
                deleted += writableDatabase.delete(
                    TABLE_ITEMS,
                    "id IN ($marks) AND is_favorite = 0",
                    chunk.map { it.toString() }.toTypedArray(),
                )
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        return deleted
    }

    /** 管理页专用：删除任意行（含收藏），不受「收藏不参与裁剪」那条不变量限制 */
    // 写路径统一监视器：说明见 delete 上方那段（BUG-04）
    @Synchronized
    fun deleteAnyByIds(ids: List<Long>): Int = deleteAnyCountingImages(ids, emptyList()).first

    /**
     * 删除任意行（含收藏），并单独回报其中**图片行**的实删数 —— 返回 (总实删数, 图片实删数)。
     *
     * 图片行一删，`clipboard/<hex>.enc` 与 `.thumb` 两份密文立刻变成孤儿文件，是否调度回收
     * 由调用方按「图片实删数」决定（BUG.md L-1464）、不能按总删除数决定（BUG.md L-1248）。
     *
     * 计数取自 SQL 的实删行数而不是候选集：候选集是快照，这几毫秒里用户可能已取消收藏或删掉
     * 该行；多报只会白跑一轮 gc，那正是 L-1248 要避免的形态。图片数由 `content_type` 的实删行
     * 给出，`rows` 仅为维持 [deleteAnyByIds] 薄包装的签名形态保留。
     */
    @Suppress("UNUSED_PARAMETER")
    private fun deleteAnyCountingImages(ids: List<Long>, rows: List<ClipboardRowSize>): Pair<Int, Int> {
        if (ids.isEmpty()) return 0 to 0
        var deleted = 0
        var images = 0
        writableDatabase.beginTransaction()
        try {
            // 两条 DELETE 相加即总实删；`content_type` 是 NOT NULL 默认 'text'，`<> ?` 不会漏行。
            for (chunk in ids.chunked(400)) {
                val marks = chunk.joinToString(",") { "?" }
                val args = chunk.map { it.toString() }.toTypedArray() + CONTENT_TYPE_IMAGE
                images += writableDatabase.delete(TABLE_ITEMS, "id IN ($marks) AND content_type = ?", args)
                deleted += writableDatabase.delete(TABLE_ITEMS, "id IN ($marks) AND content_type <> ?", args)
            }
            deleted += images
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        return deleted to images
    }

    /**
     * 按分类标签删（LIKE 命中即删，不动收藏）；传 null 删全部非收藏行。
     *
     * ⚠ 调用方必须紧跟一次图片文件回收（`ClipboardImageFiles.gc`）：本层只管行、不碰文件
     * （口径同 [deleteAll]）。
     */
    // 写路径统一监视器：说明见 delete 上方那段（BUG-04）
    @Synchronized
    fun deleteByCategory(tag: String?): Int {
        val where = if (tag == null) "is_favorite = 0" else "is_favorite = 0 AND category LIKE ?"
        val args = if (tag == null) null else arrayOf("%$tag%")
        return writableDatabase.delete(TABLE_ITEMS, where, args)
    }

    /**
     * 按内容类型删（不动收藏）：历史页「删图片」用。
     *
     * 注意与 [deleteByCategory] 的分工：`deleteByCategory(null)`（清空）删的是**全部非收藏行**
     * （文本 + 图片，用户预期「清空历史」就是清空）；本方法只删某一类的行。
     *
     * ⚠ 两条路径删掉的图片文件**都不在本层收**（DB 只管行、不碰文件）：单条删除走
     * `deleteFor`（精准），批量走 `gc`（短保护窗）—— 调用方必须紧跟一次
     * `ClipboardImageFiles.gc`。
     */
    // 写路径统一监视器：说明见 delete 上方那段（BUG-04）
    @Synchronized
    fun deleteByContentType(type: String): Int {
        if (type.isEmpty()) return 0
        return writableDatabase.delete(
            TABLE_ITEMS,
            "is_favorite = 0 AND content_type = ?",
            arrayOf(type),
        )
    }

    // ── 查询 ──

    /**
     * SELECT 列清单（分页查询与历史接口共用）。
     *
     * ⚠ [readItem] 的下标与本清单**同序**：追加列一律排在末尾（图片元数据 9–12），
     * 中间插列会静默错位（读出来的是别的列的值）。
     */
    private val selectCols = "id, encrypted_content, content_type, created_at, source_package, " +
        "source_app_name, content_hash, category, is_favorite, " +
        "image_bytes, image_w, image_h, image_mime"

    /**
     * 组装过滤条件（分类 / 仅收藏），返回 WHERE 片段与参数。
     *
     * 收藏是独立标签，可与分类并存：
     *  - [favoritesOnly] 为 true 时按收藏标记列过滤；
     *  - [category] 为 URL / NUMBER 时按「分类列是否含该标签」过滤（多标签语义，见 [whereClause]；
     *    FAVORITE 是上层的伪分类，调用方需自行转成对应标记后传 null）。
     */
    private fun whereClause(
        category: String?,
        favoritesOnly: Boolean = false,
        contentType: String? = null,
    ): Pair<String, Array<String>> {
        val where = StringBuilder("1 = 1")
        val args = ArrayList<String>(2)
        if (favoritesOnly) where.append(" AND is_favorite = 1")
        if (category != null) {
            // 多标签（2026-09-25）：category 存的是「含哪些片段」（如 `URL,NUMBER`），
            // 命中条件是**含**该标签而非等值。标签集固定且互不包含（URL / NUMBER / OTHER），
            // 所以 `LIKE '%URL%'` 不会误命中别的标签；旧库的单值（`URL`）同样被覆盖，无需迁移。
            where.append(" AND category LIKE ?")
            args.add("%$category%")
        }
        if (contentType != null) {
            // 内容类型维度（图片分类 / 搜索排除图片）：与 category 正交，图片恒 category=OTHER
            where.append(" AND content_type = ?")
            args.add(contentType)
        }
        return where.toString() to args.toTypedArray()
    }

    /**
     * 键集游标分页读取（新→旧），只解密本页 [limit] 条（BUG.md L-92）。
     *
     * **为什么不用 SQL OFFSET**：面板打开期间别的应用改一次剪贴板，库里就是「头部插一条 + 尾部裁一条」
     * （[ClipboardStore] 到上限时 `insertItem` → `trimTo` 成对发生，总条数刚好不变）⇒ 行的物理位置
     * 整体位移，OFFSET 会让下一页重复一行或跳过一行；数量比对（`count` 不变）也拦不住。
     * 键集游标只认「上一页最后扫描过的那一行的键」，位置怎么移都不会错 —— [reclassifyAll] 早就是
     * 这个口径（「游标是上一页最后一个 id 而不是 SQL OFFSET」）。
     *
     * [cursor]：`null` 表示从最新一条开始；否则是上一页 [KeyedPage.last]。
     *
     * 排序仍必须是 `created_at DESC, id DESC`：created_at 是毫秒时间戳，同毫秒的多行构成**等值组**，
     * SQLite 不承诺等值组内的顺序（计划 / 索引 / VACUUM 变化都可能改序，BUG.md L-97）⇒
     * 游标判据也必须带上 id 做等值内的次序（[ClipboardCursor.isOlderThan] 与 SQL 里的
     * `(created_at < ? OR (created_at = ? AND id < ?))` 同口径）。
     */
    fun recentPageAfter(
        cursor: ClipboardCursor?,
        limit: Int,
        category: String? = null,
        favoritesOnly: Boolean = false,
        contentType: String? = null,
        favoritesFirst: Boolean = false,
    ): KeyedPage {
        if (limit <= 0) return KeyedPage(emptyList(), 0, cursor)
        val (where, args) = whereClause(category, favoritesOnly, contentType)
        // 「收藏优先」（图片网格）：排序键升为三元组，游标判据同步升为三元 —— 少改一边就是跨页
        // 重复 / 漏行。文本列表不传它，仍按二元组走（既有口径不变）
        val order =
            if (favoritesFirst) "is_favorite DESC, created_at DESC, id DESC"
            else "created_at DESC, id DESC"
        val cursorClause = when {
            cursor == null -> ""
            favoritesFirst ->
                " AND (is_favorite < ? OR (is_favorite = ? AND (created_at < ? OR (created_at = ? AND id < ?))))"
            else -> " AND (created_at < ? OR (created_at = ? AND id < ?))"
        }
        val cursorArgs = when {
            cursor == null -> emptyArray()
            favoritesFirst -> arrayOf(
                if (cursor.favorite) "1" else "0",
                if (cursor.favorite) "1" else "0",
                cursor.createdAt.toString(),
                cursor.createdAt.toString(),
                cursor.id.toString(),
            )
            else -> arrayOf(
                cursor.createdAt.toString(),
                cursor.createdAt.toString(),
                cursor.id.toString(),
            )
        }
        val c = readableDatabase.rawQuery(
            "SELECT $selectCols FROM $TABLE_ITEMS WHERE $where$cursorClause " +
                "ORDER BY $order LIMIT $limit",
            args + cursorArgs,
        )
        c.use { cur ->
            val out = ArrayList<Item>(limit)
            var scanned = 0
            var last: ClipboardCursor? = null
            while (cur.moveToNext()) {
                scanned++
                // 游标取「扫描过的行」而不是「解密成功的条目」：整页解密失败时也必须能前进，
                // 否则下一页会原地重扫同一批行（列表路径与导出 / 搜索路径都靠这条）。
                last = if (favoritesFirst) {
                    ClipboardCursor(cur.getLong(3), cur.getLong(0), cur.getInt(8) != 0)
                } else {
                    ClipboardCursor(cur.getLong(3), cur.getLong(0))
                }
                readItem(cur)?.let { out.add(it) }
            }
            return KeyedPage(out, scanned, if (scanned > 0) last else cursor)
        }
    }

    /**
     * 键集分页结果。
     *
     * [scanned] 是扫描过的原始行数（与 [Page.nextOffset] 同口径），不是 [items] 的条数：
     * [readItem] 遇到解密失败的行会跳过，两者混用会错位（旧实现就栽在这上面，BUG.md L-92）。
     * [last] 是本次最后一个扫描行的键，交给下一页当 [recentPageAfter] 的游标；一页都没扫到时为 `null`。
     */
    data class KeyedPage(
        val items: List<Item>,
        val scanned: Int,
        val last: ClipboardCursor?,
    )

    /** 一页查询结果：[items] 为解密成功的条目，[nextOffset] 为已扫描过的原始行数（进度，不是 SQL OFFSET） */
    data class Page(val items: List<Item>, val nextOffset: Int)

    /** 分组标签重算的结果：[changed] 实际 UPDATE 的条数，[failed] 密文解不开的条数（只归因） */
    data class ReclassResult(val changed: Int, val failed: Int)

    /** 记录总数（纯 SQL 计数，不解密；可按分类/收藏/内容类型过滤） */
    fun count(
        category: String? = null,
        favoritesOnly: Boolean = false,
        contentType: String? = null,
    ): Int {
        val (where, args) = whereClause(category, favoritesOnly, contentType)
        return readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_ITEMS WHERE $where",
            args
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** 总条数（无过滤，等价 count(null, false)，供旧调用方兼容） */
    fun count(): Int = count(null, false)

    /**
     * 这批 id 里还有多少行在库里（导入计数用，BUG-13）。
     *
     * 导入要报「实际进库多少」时不能用「前后总数之差」：采集常开，导入期间用户的每次复制
     * 都会改动总数，差值会把**并发条目**算进本次导入（界面数字虚高）。只查本次插入的 id，
     * 与并发无关；顺带把「刚插入就被裁剪掉」的那部分量出来（旧时间戳的行在本机库满时最旧）。
     *
     * 分块查询：SQLite 的变量上限是 999（老版本更低），块大小取 400 留足余量。
     */
    @Synchronized
    fun countPresent(ids: List<Long>): Int {
        if (ids.isEmpty()) return 0
        var n = 0
        for (chunk in ids.chunked(400)) {
            val marks = chunk.joinToString(",") { "?" }
            readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM $TABLE_ITEMS WHERE id IN ($marks)",
                chunk.map { it.toString() }.toTypedArray(),
            ).use { c -> if (c.moveToFirst()) n += c.getInt(0) }
        }
        return n
    }

    /**
     * 导出用的库指纹：条数 / 最大 id，一次查询取两样（L-1119：不再聚合密文总长）。
     *
     * 只比对条数会在到上限后的插入 + 淘汰（`upsert` → `trimTo` 成对发生、总数不变，其 KDoc 自述）
     * 时判成「库没变」：那一趟导出的载荷既漏掉新复制的条目、也不会进丢弃计数，界面却按
     * 「全部导出成功」上报（BUG.md L-1085）。两项任一变化都说明库在动 —— 插入抬最大 id、
     * 删除改条数；就地改写（置顶 / 自愈重加密）不动条数/最大 id，此类载荷变化改前的密文总长
     * 同样抓不到，属既有边界，不是本次收敛引入的缺口。
     */
    fun exportStamp(): String =
        readableDatabase.rawQuery(
            "SELECT COUNT(*), IFNULL(MAX(id), 0) FROM $TABLE_ITEMS",
            null,
        ).use { c -> if (c.moveToFirst()) "${c.getLong(0)}:${c.getLong(1)}" else "0:0" }

    // ── 分组标签重算（存量迁移）──

    /**
     * 按当前规则重算全部分组标签（2026-09-25 多标签语义变更的存量迁移；幂等）。
     *
     * 逐条解密 → [ClipboardClassifier.classify] → 仅在有变化时 UPDATE。
     * 解密是必须的：标签由内容决定，而内容只存密文。因此只能在后台线程跑，
     * 由 [ClipboardController.start] 用一次性标记触发，跑完置位。
     *
     * 分页扫描（不一次性把全库密文读进内存）：每页 [RECLASSIFY_PAGE] 条，
     * 游标是「上一页最后一个 id」而不是 SQL OFFSET —— 重算期间用户复制入库、
     * 导入备份、按上限裁剪都会增删行，OFFSET 会随物理行位置漂移而漏扫。
     * 页内解密失败的行跳过（与列表路径同款容错）。
     *
     * 页内写入包一个事务：几百条各自成事务等于几百次 fsync，会把这趟迁移拖成
     * 秒级以上的后台长任务。
     *
     * @return 改动的条数与**解不开的条数**（后者只归因上报：密钥失配 / 单行损坏时，
     *   一次「改动 0 条」看不出是「本来就不用改」还是「全库都解不开」）
     */
    fun reclassifyAll(): ReclassResult {
        var changed = 0
        var failed = 0
        var lastId = 0L
        while (true) {
            val rows = ArrayList<Triple<Long, String, String>>(RECLASSIFY_PAGE)
            readableDatabase.rawQuery(
                // 只重算文本行：图片行的 category 恒 OTHER（图片不进 URL/NUMBER 标签体系），
                // 且它的 encrypted_content 是占位密文 —— 解密它、再对 `img:<hex>` 跑分类纯属白付
                "SELECT id, encrypted_content, content_hash FROM $TABLE_ITEMS " +
                    "WHERE id > ? AND content_type = ? ORDER BY id LIMIT $RECLASSIFY_PAGE",
                arrayOf(lastId.toString(), CONTENT_TYPE_TEXT),
            ).use { c -> while (c.moveToNext()) rows.add(Triple(c.getLong(0), c.getString(1), c.getString(2))) }
            if (rows.isEmpty()) return ReclassResult(changed, failed)
            lastId = rows.last().first
            // 解密与分类在事务**外**先算好：本库非 WAL、只有一条连接，事务内逐条解密会让整趟
            // 重算长时间独占连接，把采集入库与面板查询反复切碎（2026-11-14）。
            val planned = ArrayList<Pair<Long, String>>(rows.size)
            for ((id, encrypted, hash) in rows) {
                val text = ClipboardCrypto.decrypt(encrypted)
                if (text == null) {
                    // 与 readItem 同口径：解不开就撤销备忘（BUG.md L-199）
                    forgetReadable(hash)
                    failed++
                    continue
                }
                planned.add(id to ClipboardClassifier.classify(text))
            }
            if (planned.isEmpty()) continue
            writableDatabase.beginTransaction()
            try {
                for ((id, label) in planned) {
                    val values = ContentValues().apply { put("category", label) }
                    if (writableDatabase.update(
                            TABLE_ITEMS, values, "id = ? AND category <> ?",
                            arrayOf(id.toString(), label),
                        ) > 0
                    ) {
                        changed++
                    }
                }
                writableDatabase.setTransactionSuccessful()
            } finally {
                writableDatabase.endTransaction()
            }
        }
    }

    // ── 备份导入 ──

    /**
     * 全部内容哈希（备份导入去重用）。
     *
     * 只查 `content_hash` 一列、不解密：历史可能有几千条，逐条解密只为拿到哈希
     * 等于把整个库的明文都搬进内存，与分页加载的初衷相悖。
     */
    fun allHashes(): Set<String> {
        val out = HashSet<String>()
        readableDatabase.rawQuery("SELECT content_hash FROM $TABLE_ITEMS", null).use { c ->
            while (c.moveToNext()) {
                val h = c.getString(0)
                if (!h.isNullOrEmpty()) out.add(h)
            }
        }
        return out
    }

    /**
     * 一条待恢复的行（备份包里那一条：内容已解出、分类由调用方按**本机**规则算好）。
     *
     * 单独建类型而不是直接收 `ConfigBackup.ClipEntry`：本类的批量入口与「备份包格式」
     * 解耦，格式演进不牵动写入层。
     */
    class RestoreRow(
        val content: String,
        val createdAt: Long,
        val sourcePackage: String,
        val sourceAppName: String,
        val category: String,
        val favorite: Boolean,
    )

    /**
     * 批量恢复的结果。
     *
     * 不变式：`insertedIds.size + failed == 入参条数` —— 导入侧的
     * `present + failed + trimmedAway == planned.size` 就靠它成立（BUG.md L-1533）。
     */
    class RestoreResult(val insertedIds: List<Long>, val failed: Int)

    /**
     * 备份导入写入（批量）：保留原始时间戳与收藏标记。
     *
     * 与 [upsert] 的区别是不做「置顶」也不覆盖同 hash 的既有行——去重由调用方
     * （[allHashes] + `ConfigBackup.planClipboardImport`）先行规划，这里只负责
     * 按原样落库，否则导入的上百条历史会被统一改写成「刚刚复制」。
     *
     * ⚠ 三条性能约束（BUG.md L-1533）：
     *  ① **一块一个事务**（[RESTORE_CHUNK_ROWS] 行）：原先逐条 `insert` 各自一个隐式事务，
     *     一万行 = 一万次 fsync。刻意不包成一个大事务 —— 那会让一次磁盘满 / 库损坏
     *     放大成「一条坏行毁掉一万行」；块级最坏只丢当前这一块（≤ [RESTORE_CHUNK_ROWS]）。
     *  ② 加密在锁外（纯 CPU + Keystore，不碰库）：`ClipboardCrypto.encrypt` 每次新建
     *     `Cipher`、无共享可变状态，任意线程可并发调用；`@Synchronized` 只包住真正的写入，
     *     用户此刻的复制 / 粘贴 / 裁剪不必排在加密后面（与 L-1423 同族）。
     *  ③ [verifiedReadable] 整批作废一次（原来每条清一次，一万行 = 一万次无意义清空）：
     *     它只是「该哈希可解」的备忘，读路径解不开时会自己撤销（见 [readItem]），
     *     所以晚清几毫秒不影响正确性（BUG.md L-173 / L-199）。
     *
     * @return [RestoreResult]；内容为空 / 超单条上限 / 加密失败 / 写入失败都计入 `failed`
     */
    fun insertRestoredBatch(rows: List<RestoreRow>): RestoreResult {
        if (rows.isEmpty()) return RestoreResult(emptyList(), 0)
        // 单条上限只读一次配置：与采集路径同一口径（备份里的超长单条会让面板每次打开都为它解密一遍）
        val limitBytes = ClipboardPrefs.of(appContext).effectiveMaxItemBytes().toInt()
        val insertedIds = ArrayList<Long>(rows.size)
        var failed = 0
        for (chunk in rows.chunked(RESTORE_CHUNK_ROWS)) {
            // ① 锁外：上限判定 + AES-GCM。本块新增的驻留量 ≈ 一块 × 单条上限 × 1.37（base64），
            // 上限 500 × 256KB × 1.37 ≈ 175MB；但入参 rows 本来就把每一行的明文攥在手里，
            // 真正的峰值由它决定，这里只多一份「一块」的密文，不会攒整包的密文
            val prepared = ArrayList<ContentValues>(chunk.size)
            for (row in chunk) {
                if (rejectsRestore(row.content, limitBytes)) {
                    failed++
                    continue
                }
                val encrypted = ClipboardCrypto.encrypt(row.content)
                if (encrypted == null) {
                    failed++
                    continue
                }
                prepared.add(
                    ContentValues().apply {
                        put("encrypted_content", encrypted)
                        put("content_type", "text")
                        put("created_at", row.createdAt)
                        put("source_package", row.sourcePackage)
                        put("source_app_name", row.sourceAppName)
                        put("content_hash", stableHash(row.content))
                        put("category", row.category)
                        put("is_favorite", if (row.favorite) 1 else 0)
                    },
                )
            }
            if (prepared.isEmpty()) continue
            // ② 锁内：一块一个事务；整块失败只算这一块，不牵连其他块
            val ids = insertRestoredChunk(prepared)
            if (ids == null) {
                // 整块回滚：这一块的候选行全部计入失败
                failed += prepared.size
            } else {
                // 块内单行失败（insert 返回 -1）同样要记账，否则 insertedIds.size + failed 会小于入参条数
                failed += prepared.size - ids.size
                insertedIds.addAll(ids)
            }
        }
        // ③ 备忘整批作废一次：恢复进来的行可能是别的设备 / 密钥的密文，让下一次命中重新试解
        if (insertedIds.isNotEmpty()) verifiedReadable.clear()
        return RestoreResult(insertedIds, failed)
    }

    /**
     * 写一块（[prepared] 已加密好的行）。整块失败（开事务失败 / 磁盘满 / 库损坏 / 提交失败）
     * 返回 null，由 [insertRestoredBatch] 按「这一块全失败」记账 —— 单条约束冲突不会走到这里：
     * `insert` 自己捕获异常并返回 -1，块内其余行照常提交。
     *
     * 失败是**本块**的事：这里一条异常都不往外抛。原先逐条写时 `insert` 自己吞 `SQLException`，
     * 所以导入从不会因为写库失败而整个中断；批量入口不能把这个性质弄丢（否则一次
     * `beginTransaction` 失败 = 一万行一条都进不去，正是约定禁止的「一条坏行毁掉一万行」）。
     */
    private fun insertRestoredChunk(prepared: List<ContentValues>): List<Long>? {
        val ids = ArrayList<Long>(prepared.size)
        var committed = false
        // 日志挪到监视器之外再打：写日志文件（还有目录锁）不该占着 DB 锁
        var writeError: String? = null
        var commitError: String? = null
        synchronized(this) {
            var began = false
            try {
                // 开事务本身也可能抛（磁盘满 / 库打不开）：所以它在 try 里，且下面按 began 决定是否收尾
                writableDatabase.beginTransaction()
                began = true
                for (values in prepared) {
                    val id = writableDatabase.insert(TABLE_ITEMS, null, values)
                    if (id > 0) ids.add(id)
                }
                writableDatabase.setTransactionSuccessful()
                committed = true
            } catch (e: Exception) {
                writeError = e.javaClass.simpleName
            } finally {
                if (began) {
                    try {
                        writableDatabase.endTransaction()
                    } catch (e: Exception) {
                        // 提交阶段才失败（磁盘满）：按未提交计，宁可少报进库数也不虚报
                        commitError = e.javaClass.simpleName
                        committed = false
                    }
                }
            }
        }
        writeError?.let { Diagnostics.w(TAG, "导入分块写入失败，本块 ${prepared.size} 条整块回滚: $it") }
        // 回滚也失败时同样落到这里：不能静默吞（工程约定：错误不得静默吞）
        commitError?.let { Diagnostics.w(TAG, "导入分块提交失败: $it") }
        return if (committed) ids else null
    }

    // ── 内部 ──

    private fun readItem(c: android.database.Cursor): Item? {
        val id = c.getLong(0)
        val contentType = c.getString(2)
        val hash = c.getString(6)
        // 图片行**不解密**（列里只是占位密文）：可显示性由「文件在不在」决定（文件按 hash 派生），
        // 与 Keystore 状态解耦 —— 密钥失效后网格显示灰块，但行不会从列表里消失。
        // `content` 恒为空串：搜索匹配 / 历史页渲染 / 备份导出 / 明文预算都把它当文本，空串让
        // 这些既有路径自然降级（不命中、不占预算、不导出），见实施计划 §2.2 契约。
        if (contentType == CONTENT_TYPE_IMAGE) {
            return Item(
                id = id,
                content = "",
                contentType = contentType,
                createdAt = c.getLong(3),
                sourcePackage = c.getString(4),
                sourceAppName = c.getString(5),
                contentHash = hash,
                category = c.getString(7),
                isFavorite = c.getInt(8) != 0,
                image = ImageMeta(
                    hash = hash,
                    width = c.getInt(10),
                    height = c.getInt(11),
                    bytes = c.getLong(9),
                    mime = c.getString(12) ?: "",
                ),
            )
        }
        val encrypted = c.getString(1)
        val content = ClipboardCrypto.decrypt(encrypted) ?: run {
            // 解不开就撤销备忘：否则下一次同内容复制会因「已验证」跳过试解，白丢一次自愈机会
            // （BUG.md L-173 与 L-199 的边界）
            forgetReadable(hash)
            Diagnostics.w(TAG, "解密失败，跳过 id=$id")
            return null
        }
        rememberReadable(hash)
        return Item(
            id = id,
            content = content,
            contentType = contentType,
            createdAt = c.getLong(3),
            sourcePackage = c.getString(4),
            sourceAppName = c.getString(5),
            contentHash = hash,
            category = c.getString(7),
            isFavorite = c.getInt(8) != 0,
        )
    }

    companion object {
        private const val DB_NAME = "jinn_clipboard.db"

        /**
         * v6：把 `idx_items_created` 升级成**复合索引** `(created_at DESC, id DESC)`（BUG.md L-104）。
         *
         * L-97 给分页 SQL 补了 `, id DESC` 兜等值组的序，但索引只有 `created_at` 一列
         * ⇒ SQLite 每次分页都要 `USE TEMP B-TREE FOR LAST TERM OF ORDER BY`
         * （本机 SQLite 实测 9,999 行：深翻页 0.28 → 2.41ms，复合索引后回 0.75ms）。
         * 已装机库的索引同名已存在，改 `onCreate` 只影响全新安装 ⇒ 必须配一条迁移分支。
         */
        /**
         * v7：给「密文总长」加**表达式索引** `LENGTH(encrypted_content)`（性能优化清单 MEM-38）。
         *
         * `trimByByteBudget` 每次入库都要 `SELECT SUM(LENGTH(encrypted_content))`（hot path），
         * 而该列是整条密文（base64），全表扫要读全部内容页。表达式索引只存长度（约十几字节一行）：
         * 本机 SQLite 实测 2 万行 / 8.7MB 的表，同一条 SQL 从 `SCAN items` 17.55ms 降到
         * `SCAN items USING COVERING INDEX idx_items_bytes` 1.18ms，库体积 +2.3%，插入无可测代价。
         *
         * 与 v6 同理：`onCreate` 只覆盖全新安装，已装机库必须配迁移分支。
         */
        /**
         * v8：图片支持。加四条图片元数据列（`image_bytes/w/h/mime`，全部 NOT NULL DEFAULT，
         * 老行天然合法）+ 内容类型索引 `idx_items_ctype`。
         *
         * 索引的依据：图片的全部查询都按 `content_type` 过滤（条数计数 / 字节预算 / GC 取哈希集 /
         * 死行清理），而图片行在库中占比很小 —— 无索引时每次图片入库的裁剪都要全表扫
         * （2 万行量级，读 created_at / image_bytes / is_favorite 三列）。索引让这几条查询
         * 退化成「只扫图片行」（本机实测图片行 300 条）。
         *
         * ⚠ 列名/索引名与 `onCreate` 必须同源：两处写法漂移会让「全新安装」与「升级安装」
         * 的 schema 不一致（v4 的 content_hash 唯一索引就踩过，见 onCreate 里的注释）。
         */
        private const val DB_VERSION = 8
        private const val TABLE_ITEMS = "clipboard_items"

        /**
         * 迁移重建表时**可以搬运**的列白名单（顺序 = [createTableSql] 的列序，也 = [selectCols] 的列序）。
         *
         * `id` 必在其中：显式插 id 之后要修 `sqlite_sequence`，否则新插入会撞 id。
         * v4 时代已删的 `is_private` / `is_sensitive` / `expire_at` **不列**（不搬回来，见 v5 分支注释）。
         */
        private val REBUILD_COLUMNS = listOf(
            "id", "encrypted_content", "content_type", "created_at", "source_package",
            "source_app_name", "content_hash", "category", "is_favorite",
            "image_bytes", "image_w", "image_h", "image_mime",
        )

        /**
         * 重建表该搬哪些列：[REBUILD_COLUMNS] 与旧表实际列的**交集**，顺序取白名单。
         *
         * 两头都不能写死（BUG.md L-1421）：
         *  - 写死 v5 时代的 9 列 ⇒ v8 加的 `image_*` 不被搬运，降级再升级后图片行的尺寸 / 体积 /
         *    MIME 被建表默认值覆盖（面板显示「尺寸读不出 · 0 KB」，`image_bytes=0` 还让图片字节预算
         *    退化成「只按张数裁」）；
         *  - 写死当前 13 列 ⇒ 真 v4 库的旧表没有 `image_*`，`no such column` 让升级抛异常，整库打不开。
         *
         * 交集对两头都成立：旧表有的照搬，没有的交给建表 SQL 的 DEFAULT。
         * ⚠ 拼进 SQL 的列名**只来自** [REBUILD_COLUMNS] 这个白名单（PRAGMA 的返回值只用于判「在不在」），
         * 所以没有注入面，也不受 PRAGMA 返回顺序影响。
         */
        internal fun preservedColumns(existing: Collection<String>): List<String> =
            REBUILD_COLUMNS.filter { it in existing }

        /** [verifiedReadable] 的上限：超过就整体清空（备忘只是加速，不是正确性依赖） */
        private const val VERIFIED_MEMO_MAX = 512

        /**
         * 备份导入每块的行数（BUG.md L-1533）。
         *
         * 取 500 的三个约束：① 事务粒度 —— 一个坏块最多毁掉 500 行（导入上限
         * `ConfigBackup.MAX_CLIP_IMPORT_ITEMS` = 10 000），而不是一万行；② 锁粒度 ——
         * 每块之外释放对象监视器，用户的复制 / 粘贴最多等一块；③ 内存 —— 一块 × 单条上限
         * （256KB）× 1.37（base64）= 约 175MB 是**这一块**的增量上界，且只有「一万条全顶到
         * 256KB」那种包才挨得到；这种包光明文就已经 2.5GB，先撞的是上游而不是这里。
         */
        internal const val RESTORE_CHUNK_ROWS = 500

        /**
         * 一条恢复行是否不该入库（无可见内容 / 超单条上限）。
         *
         * 抽成纯函数是为了让「空行与上限边界」能单测（`ClipboardRestoreBatchTest`）；
         * 上限口径与采集路径同一个 [ClipboardStore.exceedsItemLimit]。
         * 判空取全仓同源的 [hasVisibleContent]，纯零宽 / BOM 等不可见形态同样不收。
         */
        internal fun rejectsRestore(content: String, maxItemBytes: Int): Boolean =
            !content.hasVisibleContent() || ClipboardStore.exceedsItemLimit(content, maxItemBytes)

        private const val TAG = "ClipboardDb"

        /**
         * 容量裁剪的优先级：越靠前越先被删除。
         * 目前只有一档，非收藏的最旧记录；收藏不参与本档（自身淘汰走 [trimFavorites] 软上限）。
         */
        private val TRIM_PRIORITY = listOf(
            "is_favorite = 0",   // 非收藏记录；收藏永不参与裁剪
        )

        /**
         * 历史密文总量预算：超出即按最旧非收藏淘汰（100 MB）。
         *
         * 注意：按库内密文（base64）体积计（`LENGTH(encrypted_content)`），
         * 不是明文字节，base64 膨胀约 4/3，故 100 MB 密文预算约对应 75 MB 明文（100 ÷ 4/3）。
         */
        const val DEFAULT_MAX_TOTAL_BYTES = 100L * 1024 * 1024

        /**
         * 按字节预算挑选应删除的记录 id（纯函数）。
         *
         * @param rows 必须按最旧在前传入（查询侧即 `ORDER BY created_at ASC`）
         * @param maxBytes 总量预算；`<= 0` 视为不限制
         * @return 应删除的 id；收藏永不出现在结果里
         *
         * 收藏计入总量但不参与淘汰，若收藏本身就超预算，可删的条目删完仍超限，
         * 此时只能停手（与条数裁剪同一条原则：宁可超限，也不删用户明确标记保留的内容）。
         */
        fun overflowIdsForByteBudget(rows: List<ClipboardRowSize>, maxBytes: Long): List<Long> {
            if (maxBytes <= 0) return emptyList()
            var total = rows.sumOf { it.bytes }
            if (total <= maxBytes) return emptyList()
            val out = ArrayList<Long>()
            for (row in rows) {
                if (total <= maxBytes) break
                if (row.favorite) continue
                // 图片行不参与文本字节淘汰（体积走 image 预算；这里它的 bytes 只是占位密文长度）
                if (row.image) continue
                out.add(row.id)
                total -= row.bytes
            }
            return out
        }

        /**
         * 图片预算的淘汰候选（纯函数）。
         *
         * 与 [favoriteOverflowIds] 的分工：这里收藏**不参与**淘汰（与文本总预算同一条不变量：
         * 收藏不因总预算被删，软上限另走 [favoriteOverflowIds]）；与 [overflowIdsForByteBudget] 的分工：条数 / 字节两个上限
         * 同时生效（文本侧只有字节上限，条数走 [ClipboardDb.trimByCount]）。
         *
         * @param rows 必须按最旧在前传入（查询侧即 `ORDER BY created_at ASC`）
         * @param maxItems 张数上限；`<= 0` 视为不限制
         * @param maxBytes 体积上限；`<= 0` 视为不限制
         */
        fun imageOverflowIds(rows: List<ClipboardRowSize>, maxItems: Int, maxBytes: Long): List<Long> {
            if (rows.isEmpty()) return emptyList()
            val itemCap = if (maxItems > 0) maxItems else rows.size
            val byteCap = if (maxBytes > 0) maxBytes else Long.MAX_VALUE
            // 额度只按**非收藏**算（收藏不占名额）：否则收藏占满张数上限后，每次复制新图
            // 都会被自己秒删（与文本侧 trimByCount 同一缺陷，2026-11-14）。
            // 字节同理：收藏字节计入总量时，收藏自身超预算会让 break 永不触发 ⇒ 一次删光全部非收藏。
            var kept = rows.count { !it.favorite }
            var bytes = rows.filter { !it.favorite }.sumOf { it.bytes }
            if (kept <= itemCap && bytes <= byteCap) return emptyList()
            val out = ArrayList<Long>()
            for (row in rows) {
                if (kept <= itemCap && bytes <= byteCap) break
                if (row.favorite) continue
                out.add(row.id)
                kept--
                bytes -= row.bytes
            }
            return out
        }

        /**
         * 收藏软上限的淘汰候选（纯函数）。
         *
         * 与 [overflowIdsForByteBudget] 的分工：这里收藏**参与**淘汰（软上限就是为它设的，
         * 见 [ClipboardPrefs.favoriteMaxItems]），条数 / 字节任一超限即从最旧开始删；
         * 那边则「收藏计入总量但不参与淘汰」（收藏永不因总预算被删）。
         *
         * 条数一本账（文本、图片合计，口径不变）；字节**两本账**：文本收藏对 [maxBytes]，
         * 收藏图片对 [maxImageBytes]。逐行从最旧扫，只删「能让某个超限维度回落」的行 ——
         * 条数超限时任一行都算；只有文本字节超限时跳过图片行，反之亦然。
         * 合成一本账时，几张收藏照片（单张可达 20MB）就能让文本字节常年超限，而文本行每条只
         * 释放几百字节 ⇒ 一次复制把全部文本收藏按最旧顺序删光。
         *
         * 收藏图片不受 [imageOverflowIds] 约束（那里收藏不参与淘汰），所以它们的字节上界只能在这里给：
         * 取图片体积上限 —— 收藏图片自身最多再占一份图片预算，不再侵占文本收藏的额度。
         *
         * @param rows 必须按最旧在前传入（查询侧即 `ORDER BY created_at ASC`）；`image` 标出图片行
         * @param maxItems 条数上限；`<= 0` 视为不限制
         * @param maxBytes 文本收藏字节上限；`<= 0` 视为不限制
         * @param maxImageBytes 收藏图片字节上限；`<= 0` 视为不限制（只为纯文本用例保留默认值，
         *        `trimFavorites` 必须显式传 [ClipboardPrefs.imageMaxBytes]）
         * @return 应删除的 id（**含收藏**；调用方必须走含收藏的删除入口 —— `trimFavorites` 用
         *         [deleteAnyCountingImages] 边删边记账，管理页用 [deleteAnyByIds]）
         */
        fun favoriteOverflowIds(
            rows: List<ClipboardRowSize>,
            maxItems: Int,
            maxBytes: Long,
            maxImageBytes: Long = 0L,
        ): List<Long> {
            if (rows.isEmpty()) return emptyList()
            val itemCap = if (maxItems > 0) maxItems else rows.size
            val textCap = if (maxBytes > 0) maxBytes else Long.MAX_VALUE
            val imageCap = if (maxImageBytes > 0) maxImageBytes else Long.MAX_VALUE
            var kept = rows.size
            var textBytes = rows.filter { !it.image }.sumOf { it.bytes }
            var imageBytes = rows.filter { it.image }.sumOf { it.bytes }
            fun within() = kept <= itemCap && textBytes <= textCap && imageBytes <= imageCap
            if (within()) return emptyList()
            val out = ArrayList<Long>()
            for (row in rows) {
                if (within()) break
                val helps = kept > itemCap ||
                    (if (row.image) imageBytes > imageCap else textBytes > textCap)
                if (!helps) continue
                out.add(row.id)
                kept--
                if (row.image) imageBytes -= row.bytes else textBytes -= row.bytes
            }
            return out
        }

        /**
         * 首屏连续填页的扫描上限（页数）：坏行密集时（如密钥整体失效）的止损。
         *
         * 取 8 页（≤400 原始行）的依据：稀疏坏行一页就够；连续坏行只可能来自
         * 「整段写入失败 / 密钥失效」，而密钥失效是全表坏、扫多少页都无解 ——
         * 上限只需覆盖「首屏附近有一段坏行」的现实情形，避免每次开面板都白解密全表。
         */
        const val FIRST_PAGE_MAX_SCAN_PAGES = 8

        /**
         * 首屏填页的**明文字节预算**：累计 `Σ(条目 UTF-8 字节)` 超过它就不再收新页（BUG.md L-91）。
         *
         * 为什么不能只限页数：`out` 的累计上限是 `limit - 1 + limit`（末页整页收下）——
         * 面板 50 条时最坏 99 条；若这 99 条都接近单条上限（256KB），
         * 解密峰值 = 99 × 256KB × [ClipboardStore.DECRYPT_ITEM_AMPLIFICATION] ≈ 61.9MB，
         * 超过 [ClipboardStore.DECRYPT_WINDOW_BUDGET_BYTES]（48MB）。填页跑在后台线程
         * `jinn-clipboard-io`，越界就是 OOM 杀 IME 进程（键盘突然消失、输入中断）。
         *
         * 按**实际明文**限预算（不是条数）：正常条目几十~几百字节时，8 页 × 50 条也就几十 KB，
         * 离预算差三个数量级 ⇒ 填页能力一点不减；只有「满额大条目 + 坏行穿插」这种极端组合
         * 才会提前收工。收工时游标停在被拒那页之前，剩下的行走正常分页 / 续扫照常取到。
         */
        val FIRST_PAGE_MAX_PLAIN_BYTES: Long = ClipboardStore.decryptWindowPlainBudgetBytes()

        /**
         * 首屏填页：连续取页直到凑满 [limit] 条**可解密**条目、或扫到末尾、或达 [maxScanPages]、
         * 或累计明文超过 [maxPlainBytes]。
         *
         * 为什么不能只取一页：解密失败的行会被 [Item] 读取路径跳过（对用户不可见），
         * 若最新的一整页恰好都是坏行，列表会拿到空结果 —— 面板据此显示空态并隐藏列表，
         * 而预取闸门要求列表非空才继续翻页（`totalItemCount > 0`）⇒ 后面还能解密的
         * 历史**永久翻不到**（功能死路）。填页让首屏要么给出真实条目，要么如实报告「有内容但读不出」。
         *
         * 健康库上只会调用一次 [fetch]（一页取满即停），无额外解密开销，
         * 因此这是纯函数：取页语义与 [recentPageAfter] 相同（游标按**扫过的原始行**前进，只解密本页），
         * 可直接 JVM 单测。
         *
         * ⚠ 返回的 [Page.items] **可能多于** [limit]（末页整页收下）—— 不能裁剪：
         * 游标已扫过这些行，裁掉就再也没人能看到它们。调用方按「一屏多几条」处理即可。
         *
         * @param total 纯 SQL 计数的原始行数（[count]；坏行也计入）
         * @param limit 每页取的行数（面板为 `ClipboardPrefs.panelPageItems`）
         * @param startOffset 从哪一行开始扫（默认 0 = 首屏；>0 = 从既有游标**续扫**，
         *   用于「扫到上限仍没凑出条目、用户点空态继续找」的场景 —— 这时不重扫前面已看过的行）
         * @param maxPlainBytes 累计明文预算（见 [FIRST_PAGE_MAX_PLAIN_BYTES]）；`<= 0` 视为不限制
         * @param fetch 取页函数，语义同 [recentPageAfter]（游标必须按扫过的原始行前进；
         *   ⚠ 键集取页器请配合 [pageAccepted] 使用：本函数被字节预算拒收末页时不会推进 offset，
         *   取页器若已把游标推过那一页，就会把该页条目永久跳过，见 BUG.md L-117）
         */
        fun fillFirstPage(
            total: Int,
            limit: Int,
            maxScanPages: Int = FIRST_PAGE_MAX_SCAN_PAGES,
            // ⚠ 新参数一律排在最后（BUG.md L-86）：`startOffset` 曾经插在 `maxScanPages` 之前，
            // 两个可选参数同为 Int ⇒ `fillFirstPage(total, 50, 8) { … }` 会把 8 静默传成 startOffset。
            // 调用方也一律用命名参数（见 ClipboardPanelView.continueScan）。
            startOffset: Int = 0,
            maxPlainBytes: Long = FIRST_PAGE_MAX_PLAIN_BYTES,
            fetch: (offset: Int, limit: Int) -> Page,
        ): Page {
            if (limit <= 0 || total <= 0 || maxScanPages <= 0) {
                return Page(emptyList(), startOffset.coerceIn(0, maxOf(total, 0)))
            }
            val out = ArrayList<Item>(limit)
            var offset = startOffset.coerceIn(0, total)
            var pages = 0
            var plainBytes = 0L
            while (out.size < limit && offset < total && pages < maxScanPages) {
                val page = fetch(offset, limit)
                // 游标没前进（坏页/异常返回）：立刻退出，否则会无限取同一页
                if (page.nextOffset <= offset) break
                // 字节预算（L-91）：先试算再决定收不收 —— 越界就整页拒收、游标留在它之前，
                // 于是这一页会被后续分页 / 续扫重新取到（不裁剪、不丢条目）。
                // 首屏非空由「第一页无条件收下」保证：页宽上限 75 条时单页最坏 75 × 256KB × 2.5 ≈ 46.9MB < 48MB 预算。
                val pageBytes = page.items.sumOf { ClipboardStore.utf8ByteSize(it.content) }
                if (out.isNotEmpty() && maxPlainBytes > 0 && plainBytes + pageBytes > maxPlainBytes) break
                out.addAll(page.items)
                plainBytes += pageBytes
                offset = page.nextOffset
                pages++
            }
            return Page(out, offset)
        }

        /**
         * 填页收尾时判断「最后取回的那一页到底有没有被接受」（BUG.md L-117）。
         *
         * [fillFirstPage] 的字节预算判据是先试算再决定收不收：接受 ⇒ 游标推进到
         * `lastFetchOffset + lastFetchedScanned`；拒收 ⇒ 游标**留在** `lastFetchOffset`。
         * 于是「返回值是否等于 `lastFetchOffset + lastFetchedScanned`」就是接受与否的充要判据。
         *
         * 为什么必须问它：键集取页器（`ClipboardPanelView` 的两个闭包）会在**取回**那一刻就记住这一页的
         * 末键；若末页被拒收而取页器仍把它当作下一页游标，那一页的条目既不在当前列表里、也再也翻不到
         * —— 与 L-92 的「漏行」同症状，成因从位置位移换成了预算拒收。
         *
         * `lastFetchedScanned <= 0` 时恒为 false（取页器原地没动，没有可推进的页；对应 fillFirstPage 的
         * 「游标不前进即退出」那一支）。
         */
        fun pageAccepted(
            nextOffsetAfterFill: Int,
            lastFetchOffset: Int,
            lastFetchedScanned: Int,
        ): Boolean =
            lastFetchedScanned > 0 && nextOffsetAfterFill == lastFetchOffset + lastFetchedScanned

        @Volatile
        private var instance: ClipboardDb? = null

        fun get(context: Context): ClipboardDb =
            instance ?: synchronized(this) {
                instance ?: ClipboardDb(context).also { db ->
                    // 剪贴板密钥的「库内还有文本密文」探针（纯 SQL 计数，不解密）。
                    // 装在唯一的实例构造点上：备份导入 / 管理页 / 文件导入都不经 ClipboardController，
                    // 装在那里会留下探针缺失的路径（缺失按 fail-closed 处理，会让这些入口无法加密）。
                    // 只数文本行：图片行的 encrypted_content 是占位密文、可显示性由文件决定，
                    // 换钥对它零影响；若把它们也算进来，「只剩图片行」会让新密钥永远不被允许创建。
                    ClipboardKeyPresence.attach { db.count(contentType = CONTENT_TYPE_TEXT) > 0 }
                    instance = db
                }
            }

        /** 迁移期给空哈希补的占位前缀（见 backfillBlankHashes）：稳定哈希是 64 位 hex，不会碰撞 */
        private const val LEGACY_HASH_PREFIX = "legacy:"

        /** `content_type` 的两种取值（文本行 / 图片行；表的 DEFAULT 是文本） */
        const val CONTENT_TYPE_TEXT = "text"
        const val CONTENT_TYPE_IMAGE = "image"

        /**
         * 图片哈希前缀。
         *
         * 与文本哈希（裸 64 位 hex）**空间隔离**：两套哈希共用一个 `content_hash` 唯一索引，
         * 前缀保证「图片不会与某段文本撞 hash」（且按前缀可一眼分辨行类型，见 `ClipboardFileImporter`）。
         * 占位方案里的 `legacy:` 同款思路。
         */
        const val IMAGE_HASH_PREFIX = "img:"

        /** 稳定哈希：内容去重与来源追踪用（不暴露原文） */
        fun stableHash(text: String): String = hex(sha256(text.toByteArray(Charsets.UTF_8)))

        /**
         * 图片哈希：对**入库原字节**取 sha256（带 [IMAGE_HASH_PREFIX]）。
         *
         * 「入库原字节」是唯一定义点：采集读到什么字节就哈希什么字节，粘贴/导出时也是这份字节 ——
         * 同一张图重复复制（同一 provider 同一份数据）必然命中；不同来源的转码版（有损重压）
         * 字节不同、各成一条，这是有意的（不做感知哈希，见实施计划 §8）。
         */
        fun imageHash(bytes: ByteArray): String =
            IMAGE_HASH_PREFIX + hex(sha256(bytes))

        private fun sha256(bytes: ByteArray): ByteArray =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun hex(bytes: ByteArray): String =
            bytes.joinToString("") { String.format(java.util.Locale.US, "%02x", it) }
    }
}

/**
 * 分页键集游标：`(收藏, created_at, id)` 三元组 —— [favorite] 只在「收藏优先」的取页里参与排序
 * （`ORDER BY is_favorite DESC, created_at DESC, id DESC`，图片网格用）；文本列表仍按二元组走
 * `ORDER BY created_at DESC, id DESC`（BUG.md L-92）。
 *
 * 为什么不是 SQL OFFSET：面板打开期间外部改一次剪贴板就是「头部插一条 + 尾部裁一条」（到上限时
 * `insertItem` → `trimTo` 成对发生，总条数不变）⇒ 行位置整体位移，OFFSET 分页会重复 / 跳过一行。
 * 键集游标只认「上一页最后扫描过的那一行的键」，位移免疫。
 *
 * 做成顶层纯数据：它同时是 [ClipboardDb.recentPageAfter] 的入参 / 出参，且 [isOlderThan] 与 SQL 里的
 * `(created_at < ? OR (created_at = ? AND id < ?))` / 三元组版本是同一口径 —— 两边必须一起改，
 * 单测就钉在它身上。
 */
data class ClipboardCursor(val createdAt: Long, val id: Long, val favorite: Boolean = false) {

    /**
     * 是否排在 [other] **之后**（更旧，即分页方向上的下一个）。
     *
     * 先比收藏（收藏在前 ⇒ 非收藏排在收藏之后），再比 created_at，等值再比 id —— 等值组（同毫秒）
     * 内不靠 id 兜序的话，跨页边界会重复或漏行（与 BUG.md L-97 补的 `, id DESC` 是同一件事的两端）。
     */
    fun isOlderThan(other: ClipboardCursor): Boolean = when {
        favorite != other.favorite -> !favorite
        createdAt != other.createdAt -> createdAt < other.createdAt
        else -> id < other.id
    }
}

/**
 * 按体积淘汰时的一行信息：id、生效字节数、是否收藏、是否图片行。
 *
 * [bytes] 的含义按行类型分：文本行 = 密文长度（base64 纯 ASCII，字符数即字节数）；
 * 图片行 = 真实文件体积（`image_bytes`）。
 *
 * 与 [ClipboardFilter] 一样做成顶层类：它同时是 [ClipboardDb.overflowIdsForByteBudget] /
 * [ClipboardDb.imageOverflowIds] 的入参类型，纯数据、可直接 JVM 单测。
 */
data class ClipboardRowSize(
    val id: Long,
    val bytes: Long,
    val favorite: Boolean,
    /** 图片行：文本的字节预算候选集里要跳过它（图片体积由 image 预算单独管） */
    val image: Boolean = false,
)

/**
 * 剪贴板列表的筛选条件：把分类栏的「伪分类」翻译成 SQL 参数。
 *
 * 分类栏有 5 个 Tab：全部 / 网址 / 数字 / 图片 / 收藏。网址、数字是真正的 `category`
 * 列取值；收藏是独立的标签列（is_favorite）；图片走 `content_type` 列。伪分类绝不能当
 * category 传给 SQL（`WHERE category = 'FAVORITE'` 恒不成立，列表永远是空的）。
 * 这个翻译必须显式做，是本项目最容易踩的坑之一。
 *
 * 文本分类（全部 / 网址 / 数字 / 收藏）默认带 `content_type = 'text'`：图片只在图片分类
 * 与网格区里出现，混进文本列表会让「点一条即上屏」的语义分叉。
 *
 * 该翻译原先在 5 处（Activity 的首页 / 下一页 / 搜索，Panel 的刷新 / 下一页）
 * 各写一遍，现在收敛到这里：一来不用重复，二来它是纯函数、不依赖 Android，能直接 JVM 单测。
 */
data class ClipboardFilter(
    /** 传给 SQL 的 category 值；收藏/图片这类伪分类此处为 null */
    val category: String?,
    val favoritesOnly: Boolean,
    /**
     * 内容类型维度（`text` / `image`；null = 不限）。
     *
     * 与 [category] **正交**：图片恒 `category='OTHER'`（不进 URL/NUMBER 标签体系），
     * 图片分类靠这一维过滤。文本分类默认传 `text`（见 [ClipboardFilter.of]，调用方可覆盖）；
     * 搜索路径同样传 `text`（见 SearchPanelView）。
     */
    val contentType: String? = null,

) {
    companion object {

        /** 伪分类：收藏（独立标签列，非 category 取值） */
        const val PSEUDO_FAVORITE = "FAVORITE"

        /**
         * 伪分类：图片（走 `content_type` 列，与 category 正交）。
         *
         * 与 [PSEUDO_FAVORITE] 同款职责：分类栏的选中值不能直接传给 category 列
         * （`WHERE category = 'IMAGE'` 恒不成立，列表永远是空的）。
         */
        const val PSEUDO_IMAGE = "IMAGE"


        /**
         * 由分类栏选中的值解析筛选条件。
         * @param raw null=全部；URL/NUMBER/OTHER=分类；FAVORITE/IMAGE=伪分类
         */
        fun of(raw: String?): ClipboardFilter = when (raw) {
            // 数据库层默认只列文本：图片由网格区（ClipboardImageGridView）承载。
            // 但调用方并非总照此口径 —— 面板与历史页在 `imageInAllGroup` 关闭（默认）时
            // 把 contentType 覆盖为 null，图片行仍以序号占位进入「全部」列表
            // （见 `ClipboardPanelView.imageRowsInAll`，2026-10-11 布局口径）
            PSEUDO_FAVORITE -> ClipboardFilter(
                null, favoritesOnly = true, contentType = ClipboardDb.CONTENT_TYPE_TEXT,
            )
            PSEUDO_IMAGE -> ClipboardFilter(null, favoritesOnly = false, contentType = ClipboardDb.CONTENT_TYPE_IMAGE)
            else -> ClipboardFilter(raw, favoritesOnly = false, contentType = ClipboardDb.CONTENT_TYPE_TEXT)
        }
    }
}
