package io.legado.app.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import io.legado.app.data.dao.ReadAloudAudioDownloadDao
import io.legado.app.data.dao.BookChapterDao
import io.legado.app.data.dao.BookContentProcessDao
import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.BookGroupDao
import io.legado.app.data.dao.BookMarkingDao
import io.legado.app.data.dao.BookSourceDao
import io.legado.app.data.dao.BookmarkDao
import io.legado.app.data.dao.CacheDao
import io.legado.app.data.dao.CookieDao
import io.legado.app.data.dao.DictRuleDao
import io.legado.app.data.dao.ExactChapterPageCountDao
import io.legado.app.data.dao.HighlightRuleDao
import io.legado.app.data.dao.HighlightTagRuleDao
import io.legado.app.data.dao.HomepageCustomSetDao
import io.legado.app.data.dao.HomepageModuleDao
import io.legado.app.data.dao.KeyboardAssistsDao
import io.legado.app.data.dao.ReadAloudVoiceDao
import io.legado.app.data.dao.readaloud.RaArchiveDao
import io.legado.app.data.dao.readaloud.RaBuildDao
import io.legado.app.data.dao.readaloud.RaCharacterDao
import io.legado.app.data.dao.readaloud.RaDirectionDao
import io.legado.app.data.dao.readaloud.RaPlanADao
import io.legado.app.data.dao.ReadRecordDao
import io.legado.app.data.dao.ReplaceRuleDao
import io.legado.app.data.dao.RssArticleDao
import io.legado.app.data.dao.RssReadRecordDao
import io.legado.app.data.dao.RssSourceDao
import io.legado.app.data.dao.RssStarDao
import io.legado.app.data.dao.RuleSubDao
import io.legado.app.data.dao.SearchBookDao
import io.legado.app.data.dao.SearchContentHistoryDao
import io.legado.app.data.dao.SearchKeywordDao
import io.legado.app.data.dao.ServerDao
import io.legado.app.data.dao.TagGroupRuleDao
import io.legado.app.data.dao.TxtTocRuleDao
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookContentProcess
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.BookMarking
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.Bookmark
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.Cookie
import io.legado.app.data.entities.DictRule
import io.legado.app.data.entities.ExactChapterPageCountEntity
import io.legado.app.data.entities.HighlightRule
import io.legado.app.data.entities.HighlightTagRule
import io.legado.app.data.entities.HomepageCustomSet
import io.legado.app.data.entities.HomepageModule
import io.legado.app.data.entities.KeyboardAssist
import io.legado.app.data.entities.ReadAloudAudioDownload
import io.legado.app.data.entities.ReadAloudVoiceEntity
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.data.entities.RssArticle
import io.legado.app.data.entities.RssReadRecord
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.RssStar
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.SearchBook
import io.legado.app.data.entities.SearchContentHistory
import io.legado.app.data.entities.SearchKeyword
import io.legado.app.data.entities.readaloud.RaAttributeObsEntity
import io.legado.app.data.entities.readaloud.RaBookIdentityEntity
import io.legado.app.data.entities.readaloud.RaChapterAnalysisEntity
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaChapterSliceEntity
import io.legado.app.data.entities.readaloud.RaArchiveCorrectionTaskEntity
import io.legado.app.data.entities.readaloud.RaArchiveProposalEntity
import io.legado.app.data.entities.readaloud.RaArchiveEntryEntity
import io.legado.app.data.entities.readaloud.RaArchiveTaskEntity
import io.legado.app.data.entities.readaloud.RaSplitRiskEntity
import io.legado.app.data.entities.readaloud.RaCharacterAliasEntity
import io.legado.app.data.entities.readaloud.RaCharacterEntity
import io.legado.app.data.entities.readaloud.RaCharacterRedirectEntity
import io.legado.app.data.entities.readaloud.RaDirectionAudioEntity
import io.legado.app.data.entities.readaloud.RaDirectionLineEntity
import io.legado.app.data.entities.readaloud.RaDirectionPlanEntity
import io.legado.app.data.entities.readaloud.RaDirectionSceneEntity
import io.legado.app.data.entities.readaloud.RaEvidenceEntity
import io.legado.app.data.entities.readaloud.RaIdentityDecisionEntity
import io.legado.app.data.entities.readaloud.RaIdentityLinkEntity
import io.legado.app.data.entities.readaloud.RaLocalMentionEntity
import io.legado.app.data.entities.readaloud.RaLocalSpeakerEntity
import io.legado.app.data.entities.readaloud.RaRelationObsEntity
import io.legado.app.data.entities.readaloud.RaSceneEntity
import io.legado.app.data.entities.readaloud.RaIdentityEventEntity
import io.legado.app.data.entities.readaloud.RaStageCheckpointEntity
import io.legado.app.data.entities.readaloud.RaUserOverrideEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.entities.readaloud.RaSegmentOverrideEntity
import io.legado.app.data.entities.readaloud.RaVoiceProfileEntity
import io.legado.app.data.entities.Server
import io.legado.app.data.entities.TagGroupRule
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.data.entities.readRecord.ReadRecord
import io.legado.app.data.entities.readRecord.ReadRecordDetail
import io.legado.app.data.entities.readRecord.ReadRecordSession
import io.legado.app.help.DefaultData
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
    version = 115,
    exportSchema = true,
    entities = [Book::class, BookGroup::class, BookSource::class, BookChapter::class,
        ReplaceRule::class, SearchBook::class, SearchKeyword::class, Cookie::class,
        RssSource::class, Bookmark::class, RssArticle::class,
        RssReadRecord::class, ReadRecordDetail::class, ReadRecordSession::class,
        RssStar::class, TxtTocRule::class, ReadRecord::class, Cache::class,
        RuleSub::class, DictRule::class, KeyboardAssist::class, Server::class,
        SearchContentHistory::class, HomepageModule::class, HomepageCustomSet::class,
        HighlightRule::class, HighlightTagRule::class, TagGroupRule::class,
        BookContentProcess::class, ReadAloudVoiceEntity::class,
        ExactChapterPageCountEntity::class,
        // [合并0716] 听书音频下载（上游件保留）
        ReadAloudAudioDownload::class,
        BookMarking::class,
        // V4 朗读分析（Room 唯一真源）
        RaBookIdentityEntity::class, RaChapterBuildEntity::class, RaChapterAnalysisEntity::class,
        RaSegmentEntity::class, RaLocalSpeakerEntity::class, RaLocalMentionEntity::class,
        RaEvidenceEntity::class, RaCharacterEntity::class, RaCharacterAliasEntity::class,
        RaAttributeObsEntity::class, RaRelationObsEntity::class, RaIdentityLinkEntity::class,
        RaIdentityDecisionEntity::class, RaCharacterRedirectEntity::class,
        RaVoiceProfileEntity::class, RaSegmentOverrideEntity::class, RaSceneEntity::class,
        RaDirectionPlanEntity::class, RaDirectionLineEntity::class,
        RaDirectionAudioEntity::class, RaDirectionSceneEntity::class,
        RaStageCheckpointEntity::class, RaUserOverrideEntity::class, RaIdentityEventEntity::class,
        // ROOM114 · 四阶段剧本与人物档案
        RaChapterSliceEntity::class, RaArchiveEntryEntity::class,
        RaArchiveTaskEntity::class, RaSplitRiskEntity::class,
        RaArchiveCorrectionTaskEntity::class, RaArchiveProposalEntity::class],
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
        AutoMigration(from = 80, to = 81),
        AutoMigration(from = 81, to = 82),
        AutoMigration(from = 82, to = 83),
        AutoMigration(from = 83, to = 84),
        AutoMigration(from = 84, to = 85),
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
        AutoMigration(from = 96, to = 97),
        AutoMigration(from = 97, to = 98),
        AutoMigration(from = 100, to = 101, spec = DatabaseMigrations.Migration_100_101::class),
        // book_marks 新表：Room AutoMigration 支持新增表，自动 CREATE TABLE
        AutoMigration(from = 101, to = 102),
        // 在线朗读源新增可空列 speed（源级语速）
        AutoMigration(from = 103, to = 104),
        AutoMigration(from = 104, to = 105)
        // v4-B4/B9：105→106（降 13 表）与 106→107（降列）改为手写迁移 ——
        // schema 快照止于 105，缺失的 106.json 无法重建整条自动迁移链
        // （见 DatabaseMigrations.migration_105_106 / migration_106_107）
        // v5-U5：107→108（readRecordSession 新增 bookUrl 归属列）同为手写迁移
        // （见 DatabaseMigrations.migration_107_108）
        // v6-收敛0716：108→109（books.disableReadRecord / 高亮 6 列 / 朗读源并发列 /
        // read_aloud_voices.excluded / 听书下载表）同为手写迁移（见 migration_108_109）
    ]
)
abstract class AppDatabase : RoomDatabase() {

    abstract val bookDao: BookDao
    abstract val bookGroupDao: BookGroupDao
    abstract val bookSourceDao: BookSourceDao
    abstract val bookChapterDao: BookChapterDao
    abstract val bookContentProcessDao: BookContentProcessDao
    abstract val readAloudVoiceDao: ReadAloudVoiceDao
    abstract val raBuildDao: RaBuildDao
    abstract val raCharacterDao: RaCharacterDao
    abstract val raDirectionDao: RaDirectionDao
    abstract val raPlanADao: RaPlanADao
    abstract val raArchiveDao: RaArchiveDao
    abstract val readAloudAudioDownloadDao: ReadAloudAudioDownloadDao
    abstract val replaceRuleDao: ReplaceRuleDao
    abstract val searchBookDao: SearchBookDao
    abstract val searchKeywordDao: SearchKeywordDao
    abstract val rssSourceDao: RssSourceDao
    abstract val bookmarkDao: BookmarkDao
    abstract val bookMarkingDao: BookMarkingDao
    abstract val rssArticleDao: RssArticleDao
    abstract val rssStarDao: RssStarDao
    abstract val rssReadRecordDao: RssReadRecordDao
    abstract val cookieDao: CookieDao
    abstract val txtTocRuleDao: TxtTocRuleDao
    abstract val readRecordDao: ReadRecordDao
    abstract val cacheDao: CacheDao
    abstract val ruleSubDao: RuleSubDao
    abstract val dictRuleDao: DictRuleDao
    abstract val exactChapterPageCountDao: ExactChapterPageCountDao
    abstract val keyboardAssistsDao: KeyboardAssistsDao
    abstract val serverDao: ServerDao
    abstract val searchContentHistoryDao: SearchContentHistoryDao
    abstract val homepageModuleDao: HomepageModuleDao
    abstract val homepageCustomSetDao: HomepageCustomSetDao
    abstract val highlightRuleDao: HighlightRuleDao
    abstract val highlightTagRuleDao: HighlightTagRuleDao
    abstract val tagGroupRuleDao: TagGroupRuleDao

    companion object {

        const val DATABASE_NAME = "legado.db"

        const val BOOK_TABLE_NAME = "books"
        const val BOOK_SOURCE_TABLE_NAME = "book_sources"
        const val RSS_SOURCE_TABLE_NAME = "rssSources"

        val dbCallback = object : Callback() {

            override fun onCreate(db: SupportSQLiteDatabase) {
                db.setLocale(Locale.CHINESE)
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                // 伴生分组默认隐藏，仅「全部」默认显示；已有数据库不受影响，用户仍可在分组管理中手动开启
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
                    select ${BookGroup.IdLocal}, '本地', -9, 0, 0
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdLocal})
                """.trimIndent()
                db.execSQL(insertBookGroupLocalSql)
                @Language("sql")
                val insertBookGroupTextSql = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdText}, '小说', -26, 0
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdText})
                """.trimIndent()
                db.execSQL(insertBookGroupTextSql)
                @Language("sql")
                val insertBookGroupMangaSql = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdManga}, '漫画', -25, 0
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdManga})
                """.trimIndent()
                db.execSQL(insertBookGroupMangaSql)
                @Language("sql")
                val insertBookGroupMusicSql = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdAudio}, '音频', -8, 0
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdAudio})
                """.trimIndent()
                db.execSQL(insertBookGroupMusicSql)
                Language("sql")
                val insertGroupReading = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdReading}, '在读', -30, 0
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdReading})
                """.trimIndent()
                db.execSQL(insertGroupReading)
                @Language("sql")
                val insertGroupUnread = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdUnread}, '未读', -29, 0
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdUnread})
                """.trimIndent()
                db.execSQL(insertGroupUnread)
                @Language("sql")
                val insertGroupReadFinished = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdReadFinished}, '已读', -28, 0
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdReadFinished})
                """.trimIndent()
                db.execSQL(insertGroupReadFinished)
                @Language("sql")
                val insertGroupReadFinishedUpdate = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdReadFinishedUpdate}, '连载已读', -27, 0
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdReadFinishedUpdate})
                """.trimIndent()
                db.execSQL(insertGroupReadFinishedUpdate)
                @Language("sql")
                val insertGroupReadFinishedComplete = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdReadFinishedComplete}, '完本已读', -26, 0
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdReadFinishedComplete})
                """.trimIndent()
                db.execSQL(insertGroupReadFinishedComplete)
                @Language("sql")
                val insertBookGroupNetNoneGroupSql = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdNetNone}, '网络未分组', -7, 0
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
                val insertBookGroupErrorSql = """
                    insert into book_groups(groupId, groupName, 'order', show) 
                    select ${BookGroup.IdError}, '更新失败', -1, 0
                    where not exists (select * from book_groups where groupId = ${BookGroup.IdError})
                """.trimIndent()
                db.execSQL(insertBookGroupErrorSql)
                @Language("sql")
                val upBookSourceLoginUiSql =
                    "update book_sources set loginUi = null where loginUi = 'null'"
                db.execSQL(upBookSourceLoginUiSql)
                @Language("sql")
                val upRssSourceLoginUiSql =
                    "update rssSources set loginUi = null where loginUi = 'null'"
                db.execSQL(upRssSourceLoginUiSql)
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

    }

}
