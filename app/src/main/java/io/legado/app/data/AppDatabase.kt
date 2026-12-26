package io.legado.app.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.util.Log
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.dao.BookChapterDao
import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.BookGroupDao
import io.legado.app.data.dao.BookHighlightDao
import io.legado.app.data.dao.BookMemoDao
import io.legado.app.data.dao.BookSourceBlacklistDao
import io.legado.app.data.dao.BookSourceDao
import io.legado.app.data.dao.SourceSimilarityFilterRecordDao
import io.legado.app.data.dao.BookmarkDao
import io.legado.app.data.dao.AutoTaskRuleDao
import io.legado.app.data.dao.CacheDao
import io.legado.app.data.dao.CookieDao
import io.legado.app.data.dao.DictRuleDao
import io.legado.app.data.dao.HttpTTSDao
import io.legado.app.data.dao.HighlightRuleDao
import io.legado.app.data.dao.KeyboardAssistsDao
import io.legado.app.data.dao.ReadRecordDao
import io.legado.app.data.dao.ReplaceRuleDao
import io.legado.app.data.dao.RssArticleDao
import io.legado.app.data.dao.RssReadRecordDao
import io.legado.app.data.dao.RssSourceDao
import io.legado.app.data.dao.RssStarDao
import io.legado.app.data.dao.RuleSubDao
import io.legado.app.data.dao.SearchBookDao
import io.legado.app.data.dao.SearchKeywordDao
import io.legado.app.data.dao.ServerDao
import io.legado.app.data.dao.TxtTocRuleDao
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.BookHighlight
import io.legado.app.data.entities.BookMemo
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourceBlacklist
import io.legado.app.data.entities.BookSourceCheckState
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.SourceSimilarityFilterRecord
import io.legado.app.data.entities.Bookmark
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.Cookie
import io.legado.app.data.entities.DictRule
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.HighlightRule
import io.legado.app.data.entities.KeyboardAssist
import io.legado.app.data.entities.ReadRecord
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.data.entities.RssArticle
import io.legado.app.data.entities.RssReadRecord
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.RssStar
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.SearchBook
import io.legado.app.data.entities.SearchKeyword
import io.legado.app.data.entities.Server
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.help.DefaultData
import io.legado.app.help.config.AppConfig
import io.legado.app.ui.main.bookshelf.BookListImportNames
import org.intellij.lang.annotations.Language
import splitties.init.appCtx
import java.util.Locale

val appDb by lazy {
    Room.databaseBuilder(appCtx, AppDatabase::class.java, AppDatabase.DATABASE_NAME)
        .fallbackToDestructiveMigrationFrom(false, 1, 2, 3, 4, 5, 6, 7, 8, 9)
        .addMigrations(*DatabaseMigrations.migrations)
        .allowMainThreadQueries()
        .addCallback(AppDatabase.dbCallback)
        .build()
}

@Database(
    version = 114,
    exportSchema = true,
    entities = [Book::class, BookGroup::class, BookSource::class, BookChapter::class,
        ReplaceRule::class, SearchBook::class, SearchKeyword::class, Cookie::class,
        RssSource::class, Bookmark::class, RssArticle::class, RssReadRecord::class,
        RssStar::class, TxtTocRule::class, ReadRecord::class, HttpTTS::class, Cache::class,
        RuleSub::class, DictRule::class, KeyboardAssist::class, Server::class,
        AutoTaskRule::class, BookHighlight::class, HighlightRule::class, BookSourceCheckState::class,
        BookMemo::class, BookSourceBlacklist::class, SourceSimilarityFilterRecord::class],
    views = [BookSourcePart::class],
    autoMigrations = [
        AutoMigration(from = 43, to = 44),
        AutoMigration(from = 44, to = 45),
        AutoMigration(from = 45, to = 46),
        AutoMigration(from = 46, to = 47),
        AutoMigration(from = 47, to = 48),
        AutoMigration(from = 48, to = 49),
        AutoMigration(from = 49, to = 50),
        AutoMigration(from = 50, to = 51),
        AutoMigration(from = 51, to = 52),
        AutoMigration(from = 52, to = 53),
        AutoMigration(from = 53, to = 54),
        AutoMigration(from = 54, to = 55, spec = DatabaseMigrations.Migration_54_55::class),
        AutoMigration(from = 55, to = 56),
        AutoMigration(from = 56, to = 57),
        AutoMigration(from = 57, to = 58),
        AutoMigration(from = 58, to = 59),
        AutoMigration(from = 59, to = 60),
        AutoMigration(from = 60, to = 61),
        AutoMigration(from = 61, to = 62),
        AutoMigration(from = 62, to = 63),
        AutoMigration(from = 63, to = 64),
        AutoMigration(from = 64, to = 65, spec = DatabaseMigrations.Migration_64_65::class),
        AutoMigration(from = 65, to = 66),
        AutoMigration(from = 66, to = 67),
        AutoMigration(from = 67, to = 68),
        AutoMigration(from = 68, to = 69),
        AutoMigration(from = 69, to = 70),
        AutoMigration(from = 70, to = 71),
        AutoMigration(from = 71, to = 72),
        AutoMigration(from = 72, to = 73),
        AutoMigration(from = 73, to = 74),
        AutoMigration(from = 74, to = 75),
        AutoMigration(from = 75, to = 76),
        AutoMigration(from = 76, to = 77),
        AutoMigration(from = 77, to = 78),
        AutoMigration(from = 78, to = 79),
        AutoMigration(from = 79, to = 80),
        AutoMigration(from = 80, to = 81, spec = DatabaseMigrations.Migration_80_81::class),
        AutoMigration(from = 81, to = 82),
        AutoMigration(from = 82, to = 83),
        AutoMigration(from = 83, to = 84, spec = DatabaseMigrations.Migration_83_84::class),
        AutoMigration(from = 84, to = 85, spec = DatabaseMigrations.Migration_84_85::class),
        AutoMigration(from = 85, to = 86),
        AutoMigration(from = 86, to = 87),
        AutoMigration(from = 87, to = 88),
        AutoMigration(from = 88, to = 89),
        AutoMigration(from = 89, to = 90),
        AutoMigration(from = 90, to = 91),
        AutoMigration(from = 91, to = 92),
        AutoMigration(from = 92, to = 93),
        AutoMigration(from = 93, to = 94),
        AutoMigration(from = 94, to = 95),
        AutoMigration(from = 95, to = 96),
        AutoMigration(from = 96, to = 97, spec = DatabaseMigrations.Migration_96_97::class),
        AutoMigration(from = 97, to = 98),
        AutoMigration(from = 98, to = 99, spec = DatabaseMigrations.Migration_98_99::class),
        AutoMigration(from = 99, to = 100),
        AutoMigration(from = 101, to = 102, spec = DatabaseMigrations.Migration_101_102::class),
        AutoMigration(from = 102, to = 103),
        AutoMigration(from = 103, to = 104),
        AutoMigration(from = 110, to = 111),
        AutoMigration(from = 111, to = 112)
    ]
)
abstract class AppDatabase : RoomDatabase() {

    abstract val autoTaskRuleDao: AutoTaskRuleDao
    abstract val bookDao: BookDao
    abstract val bookGroupDao: BookGroupDao
    abstract val bookHighlightDao: BookHighlightDao
    abstract val bookMemoDao: BookMemoDao
    abstract val highlightRuleDao: HighlightRuleDao
    abstract val bookSourceDao: BookSourceDao
    abstract val bookSourceBlacklistDao: BookSourceBlacklistDao
    abstract val sourceSimilarityFilterRecordDao: SourceSimilarityFilterRecordDao
    abstract val bookChapterDao: BookChapterDao
    abstract val replaceRuleDao: ReplaceRuleDao
    abstract val searchBookDao: SearchBookDao
    abstract val searchKeywordDao: SearchKeywordDao
    abstract val rssSourceDao: RssSourceDao
    abstract val bookmarkDao: BookmarkDao
    abstract val rssArticleDao: RssArticleDao
    abstract val rssStarDao: RssStarDao
    abstract val rssReadRecordDao: RssReadRecordDao
    abstract val cookieDao: CookieDao
    abstract val txtTocRuleDao: TxtTocRuleDao
    abstract val readRecordDao: ReadRecordDao
    abstract val httpTTSDao: HttpTTSDao
    abstract val cacheDao: CacheDao
    abstract val ruleSubDao: RuleSubDao
    abstract val dictRuleDao: DictRuleDao
    abstract val keyboardAssistsDao: KeyboardAssistsDao
    abstract val serverDao: ServerDao

    companion object {

        const val DATABASE_NAME = "legado.db"

        const val BOOK_TABLE_NAME = "books"
        const val BOOK_GROUP_TABLE_NAME = "book_groups"
        const val BOOK_SOURCE_TABLE_NAME = "book_sources"
        const val RSS_SOURCE_TABLE_NAME = "rssSources"

        val dbCallback = object : Callback() {

            override fun onCreate(db: SupportSQLiteDatabase) {
                // 只在 API 级别 23 (Marshmallow) 及以上版本尝试设置区域设置
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try {
                        Log.d("AppDatabaseCallback", "准备 设置 locale for API ${Build.VERSION.SDK_INT}...")
                        db.setLocale(Locale.CHINESE)
                        // 在 21 上报错，但无法拦截
                        Log.d("AppDatabaseCallback", "成功 设置 locale for API ${Build.VERSION.SDK_INT}.")
                    } catch (e: Exception) {
                        Log.e("AppDatabaseCallback", "错误 设置 locale in onCreate for API ${Build.VERSION.SDK_INT}", e)
                    }
                } else {
                    Log.i("AppDatabaseCallback", "跳过 setLocale for API ${Build.VERSION.SDK_INT} (below M).")
                }
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                @Language("sql")
                val insertBookGroupAllSql = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdAll}, '全部', -10, 1
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdAll})
                """.trimIndent()
                db.execSQL(insertBookGroupAllSql)
                @Language("sql")
                val insertBookGroupLocalSql = """
                    insert into book_groups(groupId, groupName, 'order', enableRefresh, show) 
                    select ${BookGroup.IdLocal}, '本地', -9, 0, 1
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdLocal})
                """.trimIndent()
                db.execSQL(insertBookGroupLocalSql)
                @Language("sql")
                val insertBookGroupMusicSql = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdAudio}, '音频', -8, 1
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdAudio})
                """.trimIndent()
                db.execSQL(insertBookGroupMusicSql)
                @Language("sql")
                val insertBookGroupNetNoneGroupSql = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdNetNone}, '网络未分组', -7, 1
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdNetNone})
                """.trimIndent()
                db.execSQL(insertBookGroupNetNoneGroupSql)
                @Language("sql")
                val insertBookGroupLocalNoneGroupSql = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdLocalNone}, '本地未分组', -6, 0
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdLocalNone})
                """.trimIndent()
                db.execSQL(insertBookGroupLocalNoneGroupSql)
                @Language("sql")
                val insertBookGroupVideoSql = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdVideo}, '视频', -5, 1
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdVideo})
                    """.trimIndent()
                db.execSQL(insertBookGroupVideoSql)
                @Language("sql")
                val insertBookGroupErrorSql = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdError}, '更新失败', -1, 1
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdError})
                """.trimIndent()
                db.execSQL(insertBookGroupErrorSql)
                runCatching {
                    insertDefaultImportGroups(db)
                }.onFailure {
                    AppLog.put("初始化书单导入系统分组失败", it)
                }
                @Language("sql")
                val upBookSourceLoginUiSql =
                    "update book_sources set loginUi = null where loginUi = 'null'"
                db.execSQL(upBookSourceLoginUiSql)
                @Language("sql")
                val upRssSourceLoginUiSql =
                    "update rssSources set loginUi = null where loginUi = 'null'"
                db.execSQL(upRssSourceLoginUiSql)
                @Language("sql")
                val upHttpTtsLoginUiSql =
                    "update httpTTS set loginUi = null where loginUi = 'null'"
                db.execSQL(upHttpTtsLoginUiSql)
                @Language("sql")
                val upHttpTtsConcurrentRateSql =
                    "update httpTTS set concurrentRate = '0' where concurrentRate is null"
                db.execSQL(upHttpTtsConcurrentRateSql)
                db.query("select * from keyboardAssists order by serialNo").use {
                    if (it.count == 0) {
                        DefaultData.keyboardAssists.forEach { keyboardAssist ->
                            val contentValues = ContentValues().apply {
                                put("type", keyboardAssist.type)
                                put("key", keyboardAssist.key)
                                put("value", keyboardAssist.value)
                                put("serialNo", keyboardAssist.serialNo)
                            }
                            db.insert(
                                "keyboardAssists",
                                SQLiteDatabase.CONFLICT_REPLACE,
                                contentValues
                            )
                        }
                    }
                }
            }
        }

        /**
         * 创建「导入中」「导入失败」两个系统分组，与「全部」「更新失败」同级。
         * 已存在同名自定义分组时为系统分组追加数字后缀，并记住最终名称。
         */
        internal fun insertDefaultImportGroups(db: SupportSQLiteDatabase) {
            val existingNames = db.query("SELECT groupName FROM book_groups").use { cursor ->
                linkedSetOf<String>().apply {
                    while (cursor.moveToNext()) {
                        cursor.getString(0)?.let(::add)
                    }
                }
            }
            val allOrder = queryGroupOrder(db, BookGroup.IdAll) ?: -10
            val groups = listOf(
                Triple(BookGroup.IdImporting, BookListImportNames.IMPORTING, allOrder + 1),
                Triple(BookGroup.IdImportFailed, BookListImportNames.IMPORT_FAILED, allOrder + 2),
            )
            groups.forEach { (groupId, baseName, order) ->
                val existing = db.query(
                    "SELECT groupName FROM book_groups WHERE groupId = ?",
                    arrayOf(groupId.toString())
                ).use { cursor ->
                    if (cursor.moveToNext()) cursor.getString(0) else null
                }
                val name = existing ?: BookListImportNames.resolve(existingNames, baseName)
                if (existing == null) {
                    // order 是 SQLite 保留关键字，必须用反引号包裹列名
                    db.execSQL(
                        "INSERT OR IGNORE INTO book_groups" +
                            "(groupId, groupName, `order`, enableRefresh, show) " +
                            "VALUES (?, ?, ?, ?, ?)",
                        arrayOf<Any>(
                            groupId,
                            name,
                            order,
                            if (groupId == BookGroup.IdImportFailed) 1 else 0,
                            1,
                        )
                    )
                }
                existingNames.add(name)
                // 只在名称实际变化时写入，避免每次开库都重复写 SharedPreferences
                if (groupId == BookGroup.IdImporting) {
                    if (AppConfig.importingGroupName != name) AppConfig.importingGroupName = name
                } else {
                    if (AppConfig.importFailedGroupName != name) AppConfig.importFailedGroupName = name
                }
            }
            // 老版本升级时把两个分组排到「全部」之后，只迁移一次；
            // 之后和「全部」一样，用户想拖到哪就拖到哪，不再干预
            if (!AppConfig.importGroupOrderPlaced) {
                val placed = runCatching {
                    placeImportGroupsBehindAll(db)
                }.onFailure {
                    AppLog.put("迁移书单导入分组顺序失败", it)
                }.isSuccess
                if (placed) AppConfig.importGroupOrderPlaced = true
            }
        }

        /**
         * 把「导入中」「导入失败」插到「全部」之后，其余分组保持原有相对顺序，
         * 顺序值统一压成连续的 1..n，避免数值无限增大。
         * 只用于老版本升级的一次性迁移和恢复备份后的重建，日常打开数据库不会调用，
         * 用户之后的拖动排序会原样保留。
         * 只更新 `order` 字段，不增删分组、不改分组名、不碰书籍数据；
         * 顺序本来就正确时一条 SQL 都不会执行。
         */
        internal fun placeImportGroupsBehindAll(db: SupportSQLiteDatabase) {
            val ordered = ArrayList<Long>()
            val currentOrder = HashMap<Long, Int>()
            db.query("SELECT groupId, `order` FROM book_groups ORDER BY `order`, groupId")
                .use { cursor ->
                    while (cursor.moveToNext()) {
                        val groupId = cursor.getLong(0)
                        ordered.add(groupId)
                        currentOrder[groupId] = cursor.getInt(1)
                    }
                }
            val allIndex = ordered.indexOf(BookGroup.IdAll)
            val importingIndex = ordered.indexOf(BookGroup.IdImporting)
            val failedIndex = ordered.indexOf(BookGroup.IdImportFailed)
            // 任一分组缺失时先不动，等默认分组补齐后再迁移，避免半迁移状态
            if (allIndex < 0 || importingIndex < 0 || failedIndex < 0) return
            if (importingIndex == allIndex + 1 && failedIndex == allIndex + 2) return
            val result = ordered.filterNot {
                it == BookGroup.IdImporting || it == BookGroup.IdImportFailed
            }.toMutableList()
            val targetIndex = result.indexOf(BookGroup.IdAll)
            if (targetIndex < 0) return
            result.add(targetIndex + 1, BookGroup.IdImporting)
            result.add(targetIndex + 2, BookGroup.IdImportFailed)
            db.beginTransaction()
            try {
                result.forEachIndexed { index, groupId ->
                    val newOrder = index + 1
                    if (currentOrder[groupId] != newOrder) {
                        // order 是 SQLite 保留关键字，必须用反引号包裹列名
                        db.execSQL(
                            "UPDATE book_groups SET `order` = ? WHERE groupId = ?",
                            arrayOf<Any>(newOrder, groupId)
                        )
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        private fun queryGroupOrder(db: SupportSQLiteDatabase, groupId: Long): Int? =
            db.query(
                "SELECT `order` FROM book_groups WHERE groupId = ?",
                arrayOf(groupId.toString())
            ).use { cursor -> if (cursor.moveToNext()) cursor.getInt(0) else null }

    }

}
