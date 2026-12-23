package io.legado.app.data

import androidx.room.DeleteColumn
import androidx.room.migration.AutoMigrationSpec
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.legado.app.constant.AppConst
import io.legado.app.constant.BookSourceType
import io.legado.app.constant.BookType

object DatabaseMigrations {

    val migrations: Array<Migration> by lazy {
        arrayOf(
            migration_10_11, migration_11_12, migration_12_13, migration_13_14,
            migration_14_15, migration_15_17, migration_17_18, migration_18_19,
            migration_19_20, migration_20_21, migration_21_22, migration_22_23,
            migration_23_24, migration_24_25, migration_25_26, migration_26_27,
            migration_27_28, migration_28_29, migration_29_30, migration_30_31,
            migration_31_32, migration_32_33, migration_33_34, migration_34_35,
            migration_35_36, migration_36_37, migration_37_38, migration_38_39,
            migration_39_40, migration_40_41, migration_41_42, migration_42_43,
            migration_82_83, migration_98_99, migration_99_100,
            migration_102_103, migration_105_106, migration_106_107, migration_107_108,
            migration_108_109, migration_109_110, migration_110_111, migration_111_112, migration_112_113,
            migration_113_114,
            migration_114_115,
            migration_115_116, migration_116_117, MIGRATION_117_118, MIGRATION_118_119,
        )
    }

    // V4-3：观察包与章节事务一起保存，断流恢复保留 explicit/inferred/default 与裁决原文。
    val migration_111_112 = object : Migration(111, 112) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `ra_chapter_analysis` ADD COLUMN `observationJson` TEXT NOT NULL DEFAULT ''")
            db.execSQL("DROP INDEX IF EXISTS `index_ra_chapter_analysis_bookKey_sourceKey_chapterIndex_contentHash_resolverVersion`")
            db.execSQL("CREATE INDEX `index_ra_chapter_analysis_bookKey_sourceKey_chapterIndex_contentHash_resolverVersion` ON `ra_chapter_analysis` (`bookKey`, `sourceKey`, `chapterIndex`, `contentHash`, `resolverVersion`)")
        }
    }

    /**
     * 112 → 113：方案 A 阶段断点、用户权威覆盖、可逆身份事件；证据补多锚/定位/语义分级。
     * 不重建、不清空既有 ra_* 数据。
     */
    val migration_112_113 = object : Migration(112, 113) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_stage_checkpoint` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `sourceKey` TEXT NOT NULL,
                    `chapterIndex` INTEGER NOT NULL, `contentHash` TEXT NOT NULL, `stage` TEXT NOT NULL,
                    `generation` INTEGER NOT NULL DEFAULT 0, `semanticVersion` TEXT NOT NULL,
                    `inputFingerprint` TEXT NOT NULL, `parentDigest` TEXT NOT NULL DEFAULT '',
                    `payloadJson` TEXT NOT NULL, `modelId` TEXT NOT NULL DEFAULT '',
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""",
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ra_stage_checkpoint_bookKey_sourceKey_chapterIndex_contentHash_stage_generation` ON `ra_stage_checkpoint` (`bookKey`, `sourceKey`, `chapterIndex`, `contentHash`, `stage`, `generation`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_stage_checkpoint_bookKey_chapterIndex` ON `ra_stage_checkpoint` (`bookKey`, `chapterIndex`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_user_override` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `subjectKey` TEXT NOT NULL,
                    `fieldKey` TEXT NOT NULL, `value` TEXT NOT NULL DEFAULT '',
                    `deleted` INTEGER NOT NULL DEFAULT 0, `locked` INTEGER NOT NULL DEFAULT 0,
                    `source` TEXT NOT NULL DEFAULT 'user', `revision` INTEGER NOT NULL DEFAULT 1,
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""",
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ra_user_override_bookKey_subjectKey_fieldKey` ON `ra_user_override` (`bookKey`, `subjectKey`, `fieldKey`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_user_override_bookKey_subjectKey` ON `ra_user_override` (`bookKey`, `subjectKey`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_identity_event` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `op` TEXT NOT NULL,
                    `localId` TEXT NOT NULL DEFAULT '', `sourceId` TEXT NOT NULL DEFAULT '',
                    `targetId` TEXT NOT NULL DEFAULT '', `evidenceIds` TEXT NOT NULL DEFAULT '[]',
                    `dependencyIds` TEXT NOT NULL DEFAULT '[]', `beforeJson` TEXT NOT NULL DEFAULT '{}',
                    `afterJson` TEXT NOT NULL DEFAULT '{}', `source` TEXT NOT NULL DEFAULT 'AUTO',
                    `revision` INTEGER NOT NULL DEFAULT 1, `revertedBy` TEXT NOT NULL DEFAULT '',
                    `reason` TEXT NOT NULL DEFAULT '', `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_identity_event_bookKey_createdAt` ON `ra_identity_event` (`bookKey`, `createdAt`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_identity_event_bookKey_sourceId` ON `ra_identity_event` (`bookKey`, `sourceId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_identity_event_bookKey_targetId` ON `ra_identity_event` (`bookKey`, `targetId`)")

            db.execSQL("ALTER TABLE `ra_evidence` ADD COLUMN `objectLocalId` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `ra_evidence` ADD COLUMN `locator` TEXT NOT NULL DEFAULT 'EXACT'")
            db.execSQL("ALTER TABLE `ra_evidence` ADD COLUMN `assertion` TEXT NOT NULL DEFAULT 'AFFIRM'")
            db.execSQL("ALTER TABLE `ra_evidence` ADD COLUMN `support` TEXT NOT NULL DEFAULT 'DIRECT'")
            db.execSQL("ALTER TABLE `ra_evidence` ADD COLUMN `anchorsJson` TEXT NOT NULL DEFAULT '[]'")
        }
    }

    private val migration_10_11 = object : Migration(10, 11) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE txtTocRules")
            db.execSQL(
                """CREATE TABLE txtTocRules(id INTEGER NOT NULL, 
                    name TEXT NOT NULL, rule TEXT NOT NULL, serialNumber INTEGER NOT NULL, 
                    enable INTEGER NOT NULL, PRIMARY KEY (id))"""
            )
        }
    }

    private val migration_11_12 = object : Migration(11, 12) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE rssSources ADD style TEXT ")
        }
    }

    private val migration_12_13 = object : Migration(12, 13) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE rssSources ADD articleStyle INTEGER NOT NULL DEFAULT 0 ")
        }
    }

    private val migration_13_14 = object : Migration(13, 14) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `books_new` (`bookUrl` TEXT NOT NULL, `tocUrl` TEXT NOT NULL, `origin` TEXT NOT NULL,
                    `originName` TEXT NOT NULL, `name` TEXT NOT NULL, `author` TEXT NOT NULL, `kind` TEXT, `customTag` TEXT, `coverUrl` TEXT, 
                    `customCoverUrl` TEXT, `intro` TEXT, `customIntro` TEXT, `charset` TEXT, `type` INTEGER NOT NULL, `group` INTEGER NOT NULL, 
                    `latestChapterTitle` TEXT, `latestChapterTime` INTEGER NOT NULL, `lastCheckTime` INTEGER NOT NULL, `lastCheckCount` INTEGER NOT NULL, 
                    `totalChapterNum` INTEGER NOT NULL, `durChapterTitle` TEXT, `durChapterIndex` INTEGER NOT NULL, `durChapterPos` INTEGER NOT NULL, 
                    `durChapterTime` INTEGER NOT NULL, `wordCount` TEXT, `canUpdate` INTEGER NOT NULL, `order` INTEGER NOT NULL, 
                    `originOrder` INTEGER NOT NULL, `useReplaceRule` INTEGER NOT NULL, `variable` TEXT, PRIMARY KEY(`bookUrl`))"""
            )
            db.execSQL("INSERT INTO books_new select * from books ")
            db.execSQL("DROP TABLE books")
            db.execSQL("ALTER TABLE books_new RENAME TO books")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_books_name_author` ON `books` (`name`, `author`) ")
        }
    }

    private val migration_14_15 = object : Migration(14, 15) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE bookmarks ADD bookAuthor TEXT NOT NULL DEFAULT ''")
        }
    }

    private val migration_15_17 = object : Migration(15, 17) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `readRecord` (`bookName` TEXT NOT NULL, `readTime` INTEGER NOT NULL, PRIMARY KEY(`bookName`))")
        }
    }

    private val migration_17_18 = object : Migration(17, 18) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `httpTTS` (`id` INTEGER NOT NULL, `name` TEXT NOT NULL, `url` TEXT NOT NULL, PRIMARY KEY(`id`))")
        }
    }

    private val migration_18_19 = object : Migration(18, 19) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `readRecordNew` (`androidId` TEXT NOT NULL, `bookName` TEXT NOT NULL, `readTime` INTEGER NOT NULL, 
                    PRIMARY KEY(`androidId`, `bookName`))"""
            )
            db.execSQL("INSERT INTO readRecordNew(androidId, bookName, readTime) select '${AppConst.androidId}' as androidId, bookName, readTime from readRecord")
            db.execSQL("DROP TABLE readRecord")
            db.execSQL("ALTER TABLE readRecordNew RENAME TO readRecord")
        }
    }
    private val migration_19_20 = object : Migration(19, 20) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE book_sources ADD bookSourceComment TEXT")
        }
    }

    private val migration_20_21 = object : Migration(20, 21) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE book_groups ADD show INTEGER NOT NULL DEFAULT 1")
        }
    }

    private val migration_21_22 = object : Migration(21, 22) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `books_new` (`bookUrl` TEXT NOT NULL, `tocUrl` TEXT NOT NULL, `origin` TEXT NOT NULL, 
                    `originName` TEXT NOT NULL, `name` TEXT NOT NULL, `author` TEXT NOT NULL, `kind` TEXT, `customTag` TEXT, 
                    `coverUrl` TEXT, `customCoverUrl` TEXT, `intro` TEXT, `customIntro` TEXT, `charset` TEXT, `type` INTEGER NOT NULL, 
                    `group` INTEGER NOT NULL, `latestChapterTitle` TEXT, `latestChapterTime` INTEGER NOT NULL, `lastCheckTime` INTEGER NOT NULL, 
                    `lastCheckCount` INTEGER NOT NULL, `totalChapterNum` INTEGER NOT NULL, `durChapterTitle` TEXT, `durChapterIndex` INTEGER NOT NULL, 
                    `durChapterPos` INTEGER NOT NULL, `durChapterTime` INTEGER NOT NULL, `wordCount` TEXT, `canUpdate` INTEGER NOT NULL, 
                    `order` INTEGER NOT NULL, `originOrder` INTEGER NOT NULL, `variable` TEXT, `readConfig` TEXT, PRIMARY KEY(`bookUrl`))"""
            )
            db.execSQL(
                """INSERT INTO books_new select `bookUrl`, `tocUrl`, `origin`, `originName`, `name`, `author`, `kind`, `customTag`, `coverUrl`, 
                    `customCoverUrl`, `intro`, `customIntro`, `charset`, `type`, `group`, `latestChapterTitle`, `latestChapterTime`, `lastCheckTime`, 
                    `lastCheckCount`, `totalChapterNum`, `durChapterTitle`, `durChapterIndex`, `durChapterPos`, `durChapterTime`, `wordCount`, `canUpdate`, 
                    `order`, `originOrder`, `variable`, null
                    from books"""
            )
            db.execSQL("DROP TABLE books")
            db.execSQL("ALTER TABLE books_new RENAME TO books")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_books_name_author` ON `books` (`name`, `author`) ")
        }
    }

    private val migration_22_23 = object : Migration(22, 23) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE chapters ADD baseUrl TEXT NOT NULL DEFAULT ''")
        }
    }

    private val migration_23_24 = object : Migration(23, 24) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `caches` (`key` TEXT NOT NULL, `value` TEXT, `deadline` INTEGER NOT NULL, PRIMARY KEY(`key`))")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_caches_key` ON `caches` (`key`)")
        }
    }

    private val migration_24_25 = object : Migration(24, 25) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `sourceSubs` 
                    (`id` INTEGER NOT NULL, `name` TEXT NOT NULL, `url` TEXT NOT NULL, `type` INTEGER NOT NULL, `customOrder` INTEGER NOT NULL, 
                    PRIMARY KEY(`id`))"""
            )
        }
    }

    private val migration_25_26 = object : Migration(25, 26) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ruleSubs` (`id` INTEGER NOT NULL, `name` TEXT NOT NULL, `url` TEXT NOT NULL, `type` INTEGER NOT NULL, 
                    `customOrder` INTEGER NOT NULL, `autoUpdate` INTEGER NOT NULL, `update` INTEGER NOT NULL, PRIMARY KEY(`id`))"""
            )
            db.execSQL(" insert into `ruleSubs` select *, 0, 0 from `sourceSubs` ")
            db.execSQL("DROP TABLE `sourceSubs`")
        }
    }

    private val migration_26_27 = object : Migration(26, 27) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(" ALTER TABLE rssSources ADD singleUrl INTEGER NOT NULL DEFAULT 0 ")
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `bookmarks1` (`time` INTEGER NOT NULL, `bookUrl` TEXT NOT NULL, `bookName` TEXT NOT NULL, 
                        `bookAuthor` TEXT NOT NULL, `chapterIndex` INTEGER NOT NULL, `chapterPos` INTEGER NOT NULL, `chapterName` TEXT NOT NULL, 
                        `bookText` TEXT NOT NULL, `content` TEXT NOT NULL, PRIMARY KEY(`time`))"""
            )
            db.execSQL(
                """insert into `bookmarks1` 
                        select `time`, `bookUrl`, `bookName`, `bookAuthor`, `chapterIndex`, `pageIndex`, `chapterName`, '', `content` 
                        from bookmarks"""
            )
            db.execSQL(" DROP TABLE `bookmarks` ")
            db.execSQL(" ALTER TABLE bookmarks1 RENAME TO bookmarks ")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_bookmarks_time` ON `bookmarks` (`time`)")
        }
    }

    private val migration_27_28 = object : Migration(27, 28) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE rssArticles ADD variable TEXT")
            db.execSQL("ALTER TABLE rssStars ADD variable TEXT")
        }
    }

    private val migration_28_29 = object : Migration(28, 29) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE rssSources ADD sourceComment TEXT")
        }
    }

    private val migration_29_30 = object : Migration(29, 30) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE chapters ADD `startFragmentId` TEXT")
            db.execSQL("ALTER TABLE chapters ADD `endFragmentId` TEXT")
            db.execSQL(
                """
                    CREATE TABLE IF NOT EXISTS `epubChapters` 
                    (`bookUrl` TEXT NOT NULL, `href` TEXT NOT NULL, `parentHref` TEXT, 
                    PRIMARY KEY(`bookUrl`, `href`), FOREIGN KEY(`bookUrl`) REFERENCES `books`(`bookUrl`) ON UPDATE NO ACTION ON DELETE CASCADE )
                """
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_epubChapters_bookUrl` ON `epubChapters` (`bookUrl`)")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_epubChapters_bookUrl_href` ON `epubChapters` (`bookUrl`, `href`)")
        }
    }

    private val migration_30_31 = object : Migration(30, 31) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE readRecord RENAME TO readRecord1")
            db.execSQL(
                """
                    CREATE TABLE IF NOT EXISTS `readRecord` (`deviceId` TEXT NOT NULL, `bookName` TEXT NOT NULL, `readTime` INTEGER NOT NULL, PRIMARY KEY(`deviceId`, `bookName`))
                """
            )
            db.execSQL("insert into readRecord (deviceId, bookName, readTime) select androidId, bookName, readTime from readRecord1")
        }
    }

    private val migration_31_32 = object : Migration(31, 32) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE `epubChapters`")
        }
    }

    private val migration_32_33 = object : Migration(32, 33) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE bookmarks RENAME TO bookmarks_old")
            db.execSQL(
                """
                    CREATE TABLE IF NOT EXISTS `bookmarks` (`time` INTEGER NOT NULL,
                    `bookName` TEXT NOT NULL, `bookAuthor` TEXT NOT NULL, `chapterIndex` INTEGER NOT NULL, 
                    `chapterPos` INTEGER NOT NULL, `chapterName` TEXT NOT NULL, `bookText` TEXT NOT NULL, 
                    `content` TEXT NOT NULL, PRIMARY KEY(`time`))
                """
            )
            db.execSQL(
                """
                    CREATE INDEX IF NOT EXISTS `index_bookmarks_bookName_bookAuthor` ON `bookmarks` (`bookName`, `bookAuthor`)
                """
            )
            db.execSQL(
                """
                    insert into bookmarks (time, bookName, bookAuthor, chapterIndex, chapterPos, chapterName, bookText, content)
                    select time, ifNull(b.name, bookName) bookName, ifNull(b.author, bookAuthor) bookAuthor, 
                    chapterIndex, chapterPos, chapterName, bookText, content from bookmarks_old o
                    left join books b on o.bookUrl = b.bookUrl
                """
            )
        }
    }

    private val migration_33_34 = object : Migration(33, 34) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `book_groups` ADD `cover` TEXT")
        }
    }

    private val migration_34_35 = object : Migration(34, 35) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `book_sources` ADD `concurrentRate` TEXT")
        }
    }

    private val migration_35_36 = object : Migration(35, 36) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `book_sources` ADD `loginUi` TEXT")
            db.execSQL("ALTER TABLE `book_sources` ADD`loginCheckJs` TEXT")
        }
    }

    private val migration_36_37 = object : Migration(36, 37) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `rssSources` ADD `loginUrl` TEXT")
            db.execSQL("ALTER TABLE `rssSources` ADD `loginUi` TEXT")
            db.execSQL("ALTER TABLE `rssSources` ADD `loginCheckJs` TEXT")
        }
    }

    private val migration_37_38 = object : Migration(37, 38) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `book_sources` ADD `respondTime` INTEGER NOT NULL DEFAULT 180000")
        }
    }

    private val migration_38_39 = object : Migration(38, 39) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `rssSources` ADD `concurrentRate` TEXT")
        }
    }

    private val migration_39_40 = object : Migration(39, 40) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `chapters` ADD `isVip` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `chapters` ADD `isPay` INTEGER NOT NULL DEFAULT 0")
        }
    }

    private val migration_40_41 = object : Migration(40, 41) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `httpTTS` ADD `loginUrl` TEXT")
            db.execSQL("ALTER TABLE `httpTTS` ADD `loginUi` TEXT")
            db.execSQL("ALTER TABLE `httpTTS` ADD `loginCheckJs` TEXT")
            db.execSQL("ALTER TABLE `httpTTS` ADD `header` TEXT")
            db.execSQL("ALTER TABLE `httpTTS` ADD `concurrentRate` TEXT")
        }
    }

    private val migration_41_42 = object : Migration(41, 42) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE 'httpTTS' ADD `contentType` TEXT")
        }
    }

    private val migration_42_43 = object : Migration(42, 43) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `chapters` ADD `isVolume` INTEGER NOT NULL DEFAULT 0")
        }
    }

    private val migration_82_83 = object : Migration(82, 83) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE readRecord RENAME TO readRecord_old")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `readRecord` (
                    `deviceId` TEXT NOT NULL,
                    `bookName` TEXT NOT NULL,
                    `bookAuthor` TEXT NOT NULL DEFAULT '',
                    `readTime` INTEGER NOT NULL DEFAULT 0,
                    `lastRead` INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(`deviceId`, `bookName`, `bookAuthor`)
                )
                """
            )
            db.execSQL(
                """
                INSERT INTO readRecord(deviceId, bookName, bookAuthor, readTime, lastRead)
                SELECT
                    rr.deviceId,
                    rr.bookName,
                    IFNULL(
                        (
                            SELECT CASE
                                WHEN COUNT(DISTINCT b.author) = 1 THEN MAX(b.author)
                                ELSE ''
                            END
                            FROM books b
                            WHERE b.name = rr.bookName
                        ),
                        ''
                    ) AS bookAuthor,
                    rr.readTime,
                    rr.lastRead
                FROM readRecord_old rr
                """
            )
            db.execSQL("DROP TABLE readRecord_old")

            db.execSQL("ALTER TABLE readRecordDetail RENAME TO readRecordDetail_old")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `readRecordDetail` (
                    `deviceId` TEXT NOT NULL,
                    `bookName` TEXT NOT NULL,
                    `bookAuthor` TEXT NOT NULL DEFAULT '',
                    `date` TEXT NOT NULL,
                    `readTime` INTEGER NOT NULL DEFAULT 0,
                    `readWords` INTEGER NOT NULL DEFAULT 0,
                    `firstReadTime` INTEGER NOT NULL DEFAULT 0,
                    `lastReadTime` INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(`deviceId`, `bookName`, `bookAuthor`, `date`)
                )
                """
            )
            db.execSQL(
                """
                INSERT INTO readRecordDetail(
                    deviceId, bookName, bookAuthor, date, readTime, readWords, firstReadTime, lastReadTime
                )
                SELECT
                    rd.deviceId,
                    rd.bookName,
                    IFNULL(
                        (
                            SELECT CASE
                                WHEN COUNT(DISTINCT b.author) = 1 THEN MAX(b.author)
                                ELSE ''
                            END
                            FROM books b
                            WHERE b.name = rd.bookName
                        ),
                        ''
                    ) AS bookAuthor,
                    rd.date,
                    rd.readTime,
                    rd.readWords,
                    rd.firstReadTime,
                    rd.lastReadTime
                FROM readRecordDetail_old rd
                """
            )
            db.execSQL("DROP TABLE readRecordDetail_old")

            db.execSQL("ALTER TABLE readRecordSession RENAME TO readRecordSession_old")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `readRecordSession` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `deviceId` TEXT NOT NULL,
                    `bookName` TEXT NOT NULL,
                    `bookAuthor` TEXT NOT NULL DEFAULT '',
                    `startTime` INTEGER NOT NULL,
                    `endTime` INTEGER NOT NULL,
                    `words` INTEGER NOT NULL
                )
                """
            )
            db.execSQL(
                """
                INSERT INTO readRecordSession(id, deviceId, bookName, bookAuthor, startTime, endTime, words)
                SELECT
                    rs.id,
                    rs.deviceId,
                    rs.bookName,
                    IFNULL(
                        (
                            SELECT CASE
                                WHEN COUNT(DISTINCT b.author) = 1 THEN MAX(b.author)
                                ELSE ''
                            END
                            FROM books b
                            WHERE b.name = rs.bookName
                        ),
                        ''
                    ) AS bookAuthor,
                    rs.startTime,
                    rs.endTime,
                    rs.words
                FROM readRecordSession_old rs
                """
            )
            db.execSQL("DROP TABLE readRecordSession_old")
        }
    }

    @Suppress("ClassName")
    class Migration_54_55 : AutoMigrationSpec {

        override fun onPostMigrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                update books set type = ${BookType.audio}
                where type = ${BookSourceType.audio}
            """.trimIndent()
            )
            db.execSQL(
                """
                update books set type = ${BookType.image}
                where type = ${BookSourceType.image}
            """.trimIndent()
            )
            db.execSQL(
                """
                update books set type = ${BookType.webFile}
                where type = ${BookSourceType.file}
            """.trimIndent()
            )
            db.execSQL(
                """
                update books set type = ${BookType.text}
                where type = ${BookSourceType.default}
            """.trimIndent()
            )
            db.execSQL(
                """
                update books set type = type | ${BookType.local}
                where origin like '${BookType.localTag}%' or origin like '${BookType.webDavTag}%'
            """.trimIndent()
            )
        }

    }


    @Suppress("ClassName")
    @DeleteColumn(
        tableName = "book_sources",
        columnName = "enabledReview"
    )
    class Migration_64_65 : AutoMigrationSpec

    //已在书架的书没有 listIntro, 搜索缓存里还留着的就补回去(缓存只保留一天, 补不到的回落到 intro)
    @Suppress("ClassName")
    class Migration_100_101 : AutoMigrationSpec {

        override fun onPostMigrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                update books set listIntro = (
                    select intro from searchBooks where searchBooks.bookUrl = books.bookUrl
                )
                where listIntro is null
            """.trimIndent()
            )
        }
    }

    private val migration_98_99 = object : Migration(98, 99) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `txtTocRules_new` (
                    `id` INTEGER NOT NULL,
                    `name` TEXT NOT NULL,
                    `chapterRule` TEXT NOT NULL,
                    `volumeRule` TEXT NOT NULL DEFAULT '',
                    `example` TEXT,
                    `serialNumber` INTEGER NOT NULL,
                    `enable` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO txtTocRules_new (id, name, chapterRule, volumeRule, example, serialNumber, enable)
                SELECT id, name, rule, '', example, serialNumber, enable FROM txtTocRules
                """.trimIndent()
            )
            db.execSQL("DROP TABLE txtTocRules")
            db.execSQL("ALTER TABLE txtTocRules_new RENAME TO txtTocRules")
            db.execSQL("ALTER TABLE highlightRules ADD COLUMN fontWeight INTEGER NOT NULL DEFAULT 400")
            db.execSQL("ALTER TABLE highlightRules ADD COLUMN isItalic INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE highlightRules ADD COLUMN npLeft REAL NOT NULL DEFAULT 0.1")
            db.execSQL("ALTER TABLE highlightRules ADD COLUMN npRight REAL NOT NULL DEFAULT 0.1")
            db.execSQL("ALTER TABLE highlightRules ADD COLUMN npTop REAL NOT NULL DEFAULT 0.1")
            db.execSQL("ALTER TABLE highlightRules ADD COLUMN npBottom REAL NOT NULL DEFAULT 0.1")
        }
    }

    private val migration_99_100 = object : Migration(99, 100) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE highlightRules ADD COLUMN fontSizeOffset INTEGER NOT NULL DEFAULT 0")
        }
    }

    /**
     * 新版阅读器统一使用空 deviceId。旧版本数据库中的记录可能仍带有 Android ID，
     * 需要在覆盖升级时归并到本地分区，否则升级后继续阅读会产生两条记录。
     * 作者为空且书架中只有一个作者时使用该作者，否则继续保留空作者；冲突行按 SQL
     * 中的聚合规则合并，以保证主键唯一。
     */
    private val migration_102_103 = object : Migration(102, 103) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // 将旧设备分区合并到本地分区；同一本书的旧空作者仅在书架存在唯一作者时归并。
            // 阅读时段记录按书名、作者和完整时间区间聚合，字段重复的记录只保留一条并取较大的字数。
            db.execSQL(
                """
                CREATE TABLE readRecord_migrated (
                    deviceId TEXT NOT NULL,
                    bookName TEXT NOT NULL,
                    bookAuthor TEXT NOT NULL DEFAULT '',
                    readTime INTEGER NOT NULL DEFAULT 0,
                    lastRead INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(deviceId, bookName, bookAuthor)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO readRecord_migrated(deviceId, bookName, bookAuthor, readTime, lastRead)
                SELECT '', bookName, canonicalAuthor, SUM(readTime), MAX(lastRead)
                FROM (
                    SELECT rr.bookName, rr.readTime, rr.lastRead,
                        CASE WHEN rr.bookAuthor <> '' THEN rr.bookAuthor ELSE COALESCE((
                            SELECT CASE WHEN COUNT(DISTINCT b.author) = 1 THEN MAX(b.author) ELSE '' END
                            FROM books b WHERE b.name = rr.bookName
                        ), '') END AS canonicalAuthor
                    FROM readRecord rr
                )
                GROUP BY bookName, canonicalAuthor
                """.trimIndent()
            )
            db.execSQL("DROP TABLE readRecord")
            db.execSQL("ALTER TABLE readRecord_migrated RENAME TO readRecord")

            db.execSQL(
                """
                CREATE TABLE readRecordDetail_migrated (
                    deviceId TEXT NOT NULL,
                    bookName TEXT NOT NULL,
                    bookAuthor TEXT NOT NULL DEFAULT '',
                    date TEXT NOT NULL,
                    readTime INTEGER NOT NULL DEFAULT 0,
                    readWords INTEGER NOT NULL DEFAULT 0,
                    firstReadTime INTEGER NOT NULL DEFAULT 0,
                    lastReadTime INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(deviceId, bookName, bookAuthor, date)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO readRecordDetail_migrated(
                    deviceId, bookName, bookAuthor, date, readTime, readWords,
                    firstReadTime, lastReadTime
                )
                SELECT '', bookName, canonicalAuthor, date, SUM(readTime), SUM(readWords),
                    COALESCE(MIN(CASE WHEN firstReadTime > 0 THEN firstReadTime ELSE NULL END), 0),
                    MAX(lastReadTime)
                FROM (
                    SELECT rd.bookName, rd.date, rd.readTime, rd.readWords,
                        rd.firstReadTime, rd.lastReadTime,
                        CASE WHEN rd.bookAuthor <> '' THEN rd.bookAuthor ELSE COALESCE((
                            SELECT CASE WHEN COUNT(DISTINCT b.author) = 1 THEN MAX(b.author) ELSE '' END
                            FROM books b WHERE b.name = rd.bookName
                        ), '') END AS canonicalAuthor
                    FROM readRecordDetail rd
                )
                GROUP BY bookName, canonicalAuthor, date
                """.trimIndent()
            )
            db.execSQL("DROP TABLE readRecordDetail")
            db.execSQL("ALTER TABLE readRecordDetail_migrated RENAME TO readRecordDetail")

            db.execSQL(
                """
                CREATE TABLE readRecordSession_migrated (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    deviceId TEXT NOT NULL,
                    bookName TEXT NOT NULL,
                    bookAuthor TEXT NOT NULL DEFAULT '',
                    startTime INTEGER NOT NULL,
                    endTime INTEGER NOT NULL,
                    words INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO readRecordSession_migrated(
                    deviceId, bookName, bookAuthor, startTime, endTime, words
                )
                SELECT '', bookName, canonicalAuthor, startTime, endTime, MAX(words)
                FROM (
                    SELECT rs.bookName, rs.startTime, rs.endTime, rs.words,
                        CASE WHEN rs.bookAuthor <> '' THEN rs.bookAuthor ELSE COALESCE((
                            SELECT CASE WHEN COUNT(DISTINCT b.author) = 1 THEN MAX(b.author) ELSE '' END
                            FROM books b WHERE b.name = rs.bookName
                        ), '') END AS canonicalAuthor
                    FROM readRecordSession rs
                )
                GROUP BY bookName, canonicalAuthor, startTime, endTime
                """.trimIndent()
            )
            db.execSQL("DROP TABLE readRecordSession")
            db.execSQL("ALTER TABLE readRecordSession_migrated RENAME TO readRecordSession")
        }
    }

    // v4-B4：AI/翻译/上游人物链全量拔除 —— 删除 13 张遗留表（表清单与 B4.3 @DeleteTable 一致；
    // 因 106.json 快照缺失、自动迁移链无法重建，改手写）
    private val migration_105_106 = object : Migration(105, 106) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS `ai_provider_profiles`")
            db.execSQL("DROP TABLE IF EXISTS `ai_model_profiles`")
            db.execSQL("DROP TABLE IF EXISTS `ai_task_presets`")
            db.execSQL("DROP TABLE IF EXISTS `ai_artifacts`")
            db.execSQL("DROP TABLE IF EXISTS `ai_chat_conversations`")
            db.execSQL("DROP TABLE IF EXISTS `ai_chat_messages`")
            db.execSQL("DROP TABLE IF EXISTS `ai_memory`")
            db.execSQL("DROP TABLE IF EXISTS `ai_prompt_presets`")
            db.execSQL("DROP TABLE IF EXISTS `book_character_profiles`")
            db.execSQL("DROP TABLE IF EXISTS `book_character_events`")
            db.execSQL("DROP TABLE IF EXISTS `book_character_relations`")
            db.execSQL("DROP TABLE IF EXISTS `book_knowledge_entries`")
            db.execSQL("DROP TABLE IF EXISTS `book_outline_nodes`")
        }
    }

    // v4-B9：book_content_processes 降列（拔除 aiArtifactId / sourceContentHash；表重建式手写迁移，
    // 自动迁移需历史 schema 106.json，本仓快照止于 105）
    /**
     * 113 → 114：四阶段剧本与人物档案。新增切片/归档表与观察/角色/声线列；
     * 全部新列带 SQLite DEFAULT，不重建任何上游表，不启用破坏性迁移。
     */
    val migration_114_115 = object : Migration(114, 115) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `ra_archive_correction_task` (`bookKey` TEXT NOT NULL, `characterId` TEXT NOT NULL, `triggersJson` TEXT NOT NULL DEFAULT '[]', `peerIdsJson` TEXT NOT NULL DEFAULT '[]', `inputDigest` TEXT NOT NULL DEFAULT '', `watermarkChapter` INTEGER NOT NULL DEFAULT -1, `status` TEXT NOT NULL DEFAULT 'PENDING', `attempts` INTEGER NOT NULL DEFAULT 0, `lastError` TEXT NOT NULL DEFAULT '', `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`bookKey`, `characterId`))")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_archive_correction_task_status_updatedAt` ON `ra_archive_correction_task` (`status`, `updatedAt`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_archive_correction_task_bookKey_status` ON `ra_archive_correction_task` (`bookKey`, `status`)")
            db.execSQL("CREATE TABLE IF NOT EXISTS `ra_archive_proposal` (`id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `characterId` TEXT NOT NULL, `peerCharacterId` TEXT, `kind` TEXT NOT NULL, `fromChapter` INTEGER NOT NULL DEFAULT -1, `toChapter` INTEGER NOT NULL DEFAULT -1, `voiceStrategy` TEXT NOT NULL DEFAULT 'NONE', `voiceLabel` TEXT NOT NULL DEFAULT '', `targetGender` TEXT NOT NULL DEFAULT '', `targetAgeBand` TEXT NOT NULL DEFAULT '', `targetRoleType` TEXT NOT NULL DEFAULT '核心', `evidenceIdsJson` TEXT NOT NULL DEFAULT '[]', `reason` TEXT NOT NULL DEFAULT '', `status` TEXT NOT NULL DEFAULT 'PENDING', `appliedEventId` TEXT NOT NULL DEFAULT '', `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_archive_proposal_bookKey_characterId_status` ON `ra_archive_proposal` (`bookKey`, `characterId`, `status`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_archive_proposal_bookKey_peerCharacterId_status` ON `ra_archive_proposal` (`bookKey`, `peerCharacterId`, `status`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_archive_proposal_bookKey_status` ON `ra_archive_proposal` (`bookKey`, `status`)")
        }
    }

    val migration_113_114 = object : Migration(113, 114) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `ra_book_identity` ADD COLUMN `bookName` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `ra_book_identity` ADD COLUMN `author` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `ra_book_identity` ADD COLUMN `chapterLabelsJson` TEXT NOT NULL DEFAULT '{}'")

            db.execSQL("ALTER TABLE `ra_segment` ADD COLUMN `sliceNoStart` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `ra_segment` ADD COLUMN `sliceNoEnd` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `ra_segment` ADD COLUMN `sliceNosJson` TEXT NOT NULL DEFAULT '[]'")
            db.execSQL("ALTER TABLE `ra_segment` ADD COLUMN `voiceProfileId` TEXT")

            db.execSQL("ALTER TABLE `ra_segment_override` ADD COLUMN `voiceProfileId` TEXT")

            listOf(
                "`groupKey` TEXT NOT NULL DEFAULT ''",
                "`subKind` TEXT NOT NULL DEFAULT ''",
                "`grade` TEXT NOT NULL DEFAULT 'C'",
                "`state` TEXT NOT NULL DEFAULT '推定'",
                "`mode` TEXT NOT NULL DEFAULT '叙述'",
                "`polarity` TEXT NOT NULL DEFAULT '肯定'",
                "`storyScope` TEXT NOT NULL DEFAULT '现场'",
                "`refsJson` TEXT NOT NULL DEFAULT '[]'",
                "`semanticKey` TEXT NOT NULL DEFAULT ''",
            ).forEach { db.execSQL("ALTER TABLE `ra_evidence` ADD COLUMN $it") }
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_evidence_bookKey_semanticKey` ON `ra_evidence` (`bookKey`, `semanticKey`)")

            listOf(
                "`storyStatus` TEXT NOT NULL DEFAULT '存续'",
                "`pinyin` TEXT NOT NULL DEFAULT ''",
                "`portraitPath` TEXT NOT NULL DEFAULT ''",
                "`genderState` TEXT NOT NULL DEFAULT '存疑'",
                "`genderGrade` TEXT NOT NULL DEFAULT ''",
                "`ageState` TEXT NOT NULL DEFAULT '存疑'",
                "`ageGrade` TEXT NOT NULL DEFAULT ''",
                "`entityConfidence` REAL NOT NULL DEFAULT 0",
                "`archiveWatermarkChapter` INTEGER NOT NULL DEFAULT -1",
                "`archiveUpdatedAt` INTEGER NOT NULL DEFAULT 0",
                "`archiveUpdatedBy` TEXT NOT NULL DEFAULT ''",
            ).forEach { db.execSQL("ALTER TABLE `ra_character` ADD COLUMN $it") }

            listOf(
                "`aliasType` TEXT NOT NULL DEFAULT '其他'",
                "`status` TEXT NOT NULL DEFAULT '已合并'",
                "`grade` TEXT NOT NULL DEFAULT 'B'",
                "`evidenceIdsJson` TEXT NOT NULL DEFAULT '[]'",
            ).forEach { db.execSQL("ALTER TABLE `ra_character_alias` ADD COLUMN $it") }

            listOf(
                "`direction` TEXT NOT NULL DEFAULT '单向'",
                "`strength` TEXT NOT NULL DEFAULT ''",
                "`toChapter` INTEGER NOT NULL DEFAULT -1",
                "`grade` TEXT NOT NULL DEFAULT 'B'",
            ).forEach { db.execSQL("ALTER TABLE `ra_relation_obs` ADD COLUMN $it") }

            db.execSQL("ALTER TABLE `ra_voice_profile` ADD COLUMN `stateKey` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `ra_voice_profile` ADD COLUMN `evidenceIdsJson` TEXT NOT NULL DEFAULT '[]'")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_voice_profile_bookKey_characterId_kind_stateKey` ON `ra_voice_profile` (`bookKey`, `characterId`, `kind`, `stateKey`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_chapter_slice` (
                    `analysisId` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `chapterIndex` INTEGER NOT NULL,
                    `sliceNo` INTEGER NOT NULL, `paragraphIndex` INTEGER NOT NULL, `fragIndex` INTEGER NOT NULL,
                    `start` INTEGER NOT NULL, `end` INTEGER NOT NULL, `text` TEXT NOT NULL,
                    `splitterVersion` TEXT NOT NULL DEFAULT '', `contentHash` TEXT NOT NULL DEFAULT '',
                    `s1Speaker` TEXT NOT NULL DEFAULT '旁白', `s1Emotion` TEXT NOT NULL DEFAULT '平静',
                    `s1Instruction` TEXT NOT NULL DEFAULT '自然朗读', `s1SoftFixed` INTEGER NOT NULL DEFAULT 0,
                    `createdAt` INTEGER NOT NULL, PRIMARY KEY(`analysisId`, `sliceNo`))""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_chapter_slice_bookKey_chapterIndex` ON `ra_chapter_slice` (`bookKey`, `chapterIndex`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_archive_entry` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `characterId` TEXT NOT NULL,
                    `groupKey` TEXT NOT NULL, `title` TEXT NOT NULL DEFAULT '',
                    `operation` TEXT NOT NULL DEFAULT 'summarize', `summary` TEXT NOT NULL DEFAULT '',
                    `sentencesJson` TEXT NOT NULL DEFAULT '[]', `periodsJson` TEXT NOT NULL DEFAULT '[]',
                    `grade` TEXT NOT NULL DEFAULT 'C', `state` TEXT NOT NULL DEFAULT '推定',
                    `locked` INTEGER NOT NULL DEFAULT 0, `stale` INTEGER NOT NULL DEFAULT 0,
                    `watermarkChapter` INTEGER NOT NULL DEFAULT -1, `baseRevision` INTEGER NOT NULL DEFAULT 0,
                    `updatedBy` TEXT NOT NULL DEFAULT '', `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_archive_entry_bookKey_characterId_groupKey` ON `ra_archive_entry` (`bookKey`, `characterId`, `groupKey`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_archive_task` (
                    `bookKey` TEXT NOT NULL, `characterId` TEXT NOT NULL,
                    `targetGroupsJson` TEXT NOT NULL DEFAULT '[]', `inputDigest` TEXT NOT NULL DEFAULT '',
                    `watermarkChapter` INTEGER NOT NULL DEFAULT -1, `status` TEXT NOT NULL DEFAULT 'PENDING',
                    `attempts` INTEGER NOT NULL DEFAULT 0, `lastError` TEXT NOT NULL DEFAULT '',
                    `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`bookKey`, `characterId`))""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_archive_task_status_updatedAt` ON `ra_archive_task` (`status`, `updatedAt`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_split_risk` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `characterId` TEXT NOT NULL,
                    `candidateCharacterId` TEXT, `surface` TEXT NOT NULL DEFAULT '',
                    `reason` TEXT NOT NULL DEFAULT '', `evidenceIdsJson` TEXT NOT NULL DEFAULT '[]',
                    `status` TEXT NOT NULL DEFAULT 'OPEN', `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_split_risk_bookKey_characterId_status` ON `ra_split_risk` (`bookKey`, `characterId`, `status`)")
        }
    }

    private val migration_106_107 = object : Migration(106, 107) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `book_content_processes_new` (
                    `id` TEXT NOT NULL,
                    `bookUrl` TEXT NOT NULL,
                    `chapterIndex` INTEGER,
                    `kind` TEXT NOT NULL,
                    `stage` TEXT NOT NULL,
                    `target` TEXT NOT NULL,
                    `anchorJson` TEXT NOT NULL,
                    `actionJson` TEXT NOT NULL,
                    `styleJson` TEXT,
                    `source` TEXT NOT NULL,
                    `enabled` INTEGER NOT NULL,
                    `sortOrder` INTEGER NOT NULL,
                    `status` INTEGER NOT NULL,
                    `schemaVersion` INTEGER NOT NULL,
                    `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO `book_content_processes_new` (
                    `id`, `bookUrl`, `chapterIndex`, `kind`, `stage`, `target`,
                    `anchorJson`, `actionJson`, `styleJson`, `source`, `enabled`,
                    `sortOrder`, `status`, `schemaVersion`, `createdAt`, `updatedAt`
                )
                SELECT `id`, `bookUrl`, `chapterIndex`, `kind`, `stage`, `target`,
                    `anchorJson`, `actionJson`, `styleJson`, `source`, `enabled`,
                    `sortOrder`, `status`, `schemaVersion`, `createdAt`, `updatedAt`
                FROM `book_content_processes`
                """.trimIndent()
            )
            db.execSQL("DROP TABLE `book_content_processes`")
            db.execSQL("ALTER TABLE `book_content_processes_new` RENAME TO `book_content_processes`")
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_book_content_processes_bookUrl_chapterIndex_enabled_sortOrder` " +
                    "ON `book_content_processes` (`bookUrl`, `chapterIndex`, `enabled`, `sortOrder`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_book_content_processes_bookUrl_kind` " +
                    "ON `book_content_processes` (`bookUrl`, `kind`)"
            )
        }
    }

    // v5-U5：readRecordSession 新增 bookUrl 归属列（上游 105→106 同构增量；本仓 106/107 为我方
    // 降表降列，故按本链版本号写作 107→108 手写迁移；列定义与上游 106.json 一致）
    private val migration_107_108 = object : Migration(107, 108) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE `readRecordSession` ADD COLUMN `bookUrl` TEXT NOT NULL DEFAULT ''"
            )
        }
    }
    /**
     * 108 → 109：收敛 0716——对齐上游新增（按我方自编号体系）。
     * - books：+`disableReadRecord`（单本关闭阅读记录；全局开关见 LocalPreferences）
     * - highlightRules：+命中字距/行距 + 九宫格左右偏移 共 6 列
     * - httpTTS：+`synthesisThreadCount`（源声明并发上限 1..8）
     * - read_aloud_voices：+`excluded`（用户主动排除；行保留防复插）
     * - 新表 read_aloud_audio_downloads（听书音频下载进度；章节+句子两条进度共用）
     */
    private val migration_108_109 = object : Migration(108, 109) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `books` ADD COLUMN `disableReadRecord` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `highlightRules` ADD COLUMN `letterSpacingBefore` REAL NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `highlightRules` ADD COLUMN `letterSpacingAfter` REAL NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `highlightRules` ADD COLUMN `lineSpacingTop` REAL NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `highlightRules` ADD COLUMN `lineSpacingBottom` REAL NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `highlightRules` ADD COLUMN `bgLengthOffsetLeft` REAL NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `highlightRules` ADD COLUMN `bgLengthOffsetRight` REAL NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `httpTTS` ADD COLUMN `synthesisThreadCount` INTEGER NOT NULL DEFAULT 1")
            db.execSQL("ALTER TABLE `read_aloud_voices` ADD COLUMN `excluded` INTEGER NOT NULL DEFAULT 0")
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `read_aloud_audio_downloads` (
                    `bookUrl` TEXT NOT NULL, `chapterIndex` INTEGER NOT NULL, `title` TEXT NOT NULL,
                    `files` TEXT NOT NULL, `createTime` INTEGER NOT NULL,
                    PRIMARY KEY(`bookUrl`, `chapterIndex`))"""
            )
        }
    }

    /**
     * 109 → 110：拔除在线朗读（HttpTTS）——实体与 Dao 撤除、表保留不删。
     * 仅对齐 Room 实体集变化（identity hash 换新）；`httpTTS` 表结构与数据原地保留，
     * 供旧备份/降级排查兼容，不读不写零成本。
     */
    private val migration_109_110 = object : Migration(109, 110) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // 有意留空：只换版本号，不动任何表。
        }
    }

    /**
     * 110 → 111：V4 朗读分析数据底座。
     * - 删除旧的逐章分析表与按名字的声线绑定表（用户是唯一使用者，不做数据迁移）。
     * - 新建 ra_* 表；Room 唯一真源，人物身份用 chr_* 稳定 ID。
     */
    val migration_110_111 = object : Migration(110, 111) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS `chapter_speech_analysis`")
            db.execSQL("DROP TABLE IF EXISTS `chapter_speech_segments`")
            db.execSQL("DROP TABLE IF EXISTS `book_voice_bindings`")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_book_identity` (
                    `bookUrl` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `sourceKey` TEXT NOT NULL,
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`bookUrl`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_book_identity_bookKey` ON `ra_book_identity` (`bookKey`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_book_identity_bookKey_sourceKey` ON `ra_book_identity` (`bookKey`, `sourceKey`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_chapter_build` (
                    `bookKey` TEXT NOT NULL, `sourceKey` TEXT NOT NULL, `chapterIndex` INTEGER NOT NULL,
                    `contentHash` TEXT NOT NULL DEFAULT '', `state` TEXT NOT NULL,
                    `analysisId` TEXT, `failReason` TEXT NOT NULL DEFAULT '',
                    `attempts` INTEGER NOT NULL DEFAULT 0,
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`bookKey`, `sourceKey`, `chapterIndex`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_chapter_build_bookKey_state` ON `ra_chapter_build` (`bookKey`, `state`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_chapter_analysis` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `sourceKey` TEXT NOT NULL,
                    `chapterIndex` INTEGER NOT NULL, `contentHash` TEXT NOT NULL,
                    `resolverVersion` TEXT NOT NULL, `status` TEXT NOT NULL,
                    `origin` TEXT NOT NULL DEFAULT 'FOREGROUND', `batchId` TEXT,
                    `modelId` TEXT NOT NULL DEFAULT '', `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ra_chapter_analysis_bookKey_sourceKey_chapterIndex_contentHash_resolverVersion` ON `ra_chapter_analysis` (`bookKey`, `sourceKey`, `chapterIndex`, `contentHash`, `resolverVersion`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_chapter_analysis_bookKey_chapterIndex_updatedAt` ON `ra_chapter_analysis` (`bookKey`, `chapterIndex`, `updatedAt`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_segment` (
                    `id` TEXT NOT NULL, `analysisId` TEXT NOT NULL, `bookKey` TEXT NOT NULL,
                    `chapterIndex` INTEGER NOT NULL, `paragraphIndex` INTEGER NOT NULL,
                    `start` INTEGER NOT NULL, `end` INTEGER NOT NULL, `chapterPosition` INTEGER NOT NULL,
                    `text` TEXT NOT NULL, `roleType` TEXT NOT NULL, `seq` INTEGER NOT NULL DEFAULT 0,
                    `localSpeakerId` TEXT, `characterId` TEXT, `surfaceName` TEXT NOT NULL DEFAULT '',
                    `confidence` REAL NOT NULL DEFAULT 0, `source` TEXT NOT NULL DEFAULT 'rule',
                    `voiceEffect` TEXT NOT NULL DEFAULT '', `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_segment_analysisId` ON `ra_segment` (`analysisId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_segment_bookKey_chapterIndex_paragraphIndex` ON `ra_segment` (`bookKey`, `chapterIndex`, `paragraphIndex`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_segment_characterId` ON `ra_segment` (`characterId`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_local_speaker` (
                    `id` TEXT NOT NULL, `analysisId` TEXT NOT NULL, `localKey` TEXT NOT NULL,
                    `surfaceNames` TEXT NOT NULL, `primaryName` TEXT NOT NULL,
                    `roleType` TEXT NOT NULL DEFAULT '', `gender` TEXT NOT NULL DEFAULT '',
                    `ageBand` TEXT NOT NULL DEFAULT '', `batchEntityId` TEXT, `characterId` TEXT,
                    `resolution` TEXT NOT NULL, `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_local_speaker_analysisId` ON `ra_local_speaker` (`analysisId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_local_speaker_characterId` ON `ra_local_speaker` (`characterId`)")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ra_local_speaker_analysisId_localKey` ON `ra_local_speaker` (`analysisId`, `localKey`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_local_mention` (
                    `id` TEXT NOT NULL, `analysisId` TEXT NOT NULL, `localKey` TEXT NOT NULL,
                    `surfaceNames` TEXT NOT NULL, `primaryName` TEXT NOT NULL,
                    `roleType` TEXT NOT NULL DEFAULT '', `gender` TEXT NOT NULL DEFAULT '',
                    `ageBand` TEXT NOT NULL DEFAULT '', `batchEntityId` TEXT, `characterId` TEXT,
                    `resolution` TEXT NOT NULL, `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_local_mention_analysisId` ON `ra_local_mention` (`analysisId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_local_mention_characterId` ON `ra_local_mention` (`characterId`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_evidence` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `analysisId` TEXT NOT NULL,
                    `sourceChapter` INTEGER NOT NULL, `paragraphIndex` INTEGER NOT NULL,
                    `start` INTEGER NOT NULL, `end` INTEGER NOT NULL, `excerpt` TEXT NOT NULL,
                    `type` TEXT NOT NULL, `subjectLocalId` TEXT NOT NULL DEFAULT '',
                    `objectText` TEXT NOT NULL DEFAULT '', `scope` TEXT NOT NULL DEFAULT 'MAIN_TEXT',
                    `verified` INTEGER NOT NULL DEFAULT 1, `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_evidence_bookKey` ON `ra_evidence` (`bookKey`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_evidence_analysisId` ON `ra_evidence` (`analysisId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_evidence_subjectLocalId` ON `ra_evidence` (`subjectLocalId`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_segment_override` (
                    `bookKey` TEXT NOT NULL, `chapterIndex` INTEGER NOT NULL,
                    `paragraphIndex` INTEGER NOT NULL, `textHash` TEXT NOT NULL,
                    `characterId` TEXT,
                    `narrator` INTEGER NOT NULL DEFAULT 0,
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`bookKey`, `chapterIndex`, `paragraphIndex`, `textHash`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_segment_override_characterId` ON `ra_segment_override` (`characterId`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_character` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `displayName` TEXT NOT NULL,
                    `roleType` TEXT NOT NULL DEFAULT '核心', `gender` TEXT NOT NULL DEFAULT '男',
                    `ageBand` TEXT NOT NULL DEFAULT '男青年', `status` TEXT NOT NULL,
                    `firstChapter` INTEGER NOT NULL DEFAULT 0, `lastChapter` INTEGER NOT NULL DEFAULT 0,
                    `appearanceCount` INTEGER NOT NULL DEFAULT 0,
                    `userEdited` INTEGER NOT NULL DEFAULT 0,
                    `identityRevision` INTEGER NOT NULL DEFAULT 0,
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_character_bookKey_status` ON `ra_character` (`bookKey`, `status`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_character_bookKey_displayName` ON `ra_character` (`bookKey`, `displayName`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_character_alias` (
                    `bookKey` TEXT NOT NULL, `normalized` TEXT NOT NULL, `characterId` TEXT NOT NULL,
                    `surface` TEXT NOT NULL, `source` TEXT NOT NULL DEFAULT 'ai',
                    `isGeneric` INTEGER NOT NULL DEFAULT 0, `firstChapter` INTEGER NOT NULL DEFAULT 0,
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`bookKey`, `normalized`, `characterId`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_character_alias_characterId` ON `ra_character_alias` (`characterId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_character_alias_bookKey_normalized` ON `ra_character_alias` (`bookKey`, `normalized`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_attribute_obs` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `characterId` TEXT NOT NULL,
                    `key` TEXT NOT NULL, `value` TEXT NOT NULL,
                    `fromChapter` INTEGER NOT NULL DEFAULT 0,
                    `evidenceId` TEXT NOT NULL DEFAULT '', `source` TEXT NOT NULL,
                    `confidence` REAL NOT NULL DEFAULT 1,
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_attribute_obs_characterId` ON `ra_attribute_obs` (`characterId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_attribute_obs_bookKey_key` ON `ra_attribute_obs` (`bookKey`, `key`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_relation_obs` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `characterId` TEXT NOT NULL,
                    `relation` TEXT NOT NULL, `targetCharacterId` TEXT,
                    `targetText` TEXT NOT NULL DEFAULT '', `fromChapter` INTEGER NOT NULL DEFAULT 0,
                    `evidenceId` TEXT NOT NULL DEFAULT '',
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_relation_obs_characterId` ON `ra_relation_obs` (`characterId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_relation_obs_targetCharacterId` ON `ra_relation_obs` (`targetCharacterId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_relation_obs_bookKey` ON `ra_relation_obs` (`bookKey`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_identity_link` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `aCharacterId` TEXT NOT NULL,
                    `bCharacterId` TEXT NOT NULL, `kind` TEXT NOT NULL, `source` TEXT NOT NULL,
                    `evidenceIds` TEXT NOT NULL DEFAULT '[]', `decisionId` TEXT NOT NULL DEFAULT '',
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_identity_link_bookKey_aCharacterId` ON `ra_identity_link` (`bookKey`, `aCharacterId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_identity_link_bookKey_bCharacterId` ON `ra_identity_link` (`bookKey`, `bCharacterId`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_identity_decision` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `localSpeakerId` TEXT NOT NULL,
                    `candidateIds` TEXT NOT NULL DEFAULT '[]', `verdict` TEXT NOT NULL,
                    `chosenCharacterId` TEXT, `confidence` REAL NOT NULL DEFAULT 0,
                    `reason` TEXT NOT NULL DEFAULT '', `evidenceIds` TEXT NOT NULL DEFAULT '[]',
                    `modelId` TEXT NOT NULL DEFAULT '', `createdAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_identity_decision_bookKey_createdAt` ON `ra_identity_decision` (`bookKey`, `createdAt`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_identity_decision_localSpeakerId` ON `ra_identity_decision` (`localSpeakerId`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_character_redirect` (
                    `fromCharacterId` TEXT NOT NULL, `toCharacterId` TEXT NOT NULL,
                    `reason` TEXT NOT NULL DEFAULT '', `createdAt` INTEGER NOT NULL,
                    PRIMARY KEY(`fromCharacterId`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_character_redirect_toCharacterId` ON `ra_character_redirect` (`toCharacterId`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_voice_profile` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `characterId` TEXT NOT NULL,
                    `kind` TEXT NOT NULL, `label` TEXT NOT NULL,
                    `castingKey` TEXT NOT NULL DEFAULT '', `voiceTag` TEXT NOT NULL DEFAULT '',
                    `voiceEntryId` TEXT NOT NULL DEFAULT '', `rangeJson` TEXT NOT NULL DEFAULT '',
                    `locked` INTEGER NOT NULL DEFAULT 0, `source` TEXT NOT NULL DEFAULT 'auto',
                    `voiceRevision` INTEGER NOT NULL DEFAULT 0,
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_voice_profile_bookKey_characterId` ON `ra_voice_profile` (`bookKey`, `characterId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_voice_profile_bookKey_voiceTag` ON `ra_voice_profile` (`bookKey`, `voiceTag`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_scene` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `name` TEXT NOT NULL,
                    `firstChapter` INTEGER NOT NULL DEFAULT 0, `lastChapter` INTEGER NOT NULL DEFAULT 0,
                    `attributesJson` TEXT NOT NULL DEFAULT '{}',
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_scene_bookKey_name` ON `ra_scene` (`bookKey`, `name`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_direction_plan` (
                    `id` TEXT NOT NULL, `analysisId` TEXT NOT NULL, `bookKey` TEXT NOT NULL,
                    `chapterIndex` INTEGER NOT NULL, `module` TEXT NOT NULL, `status` TEXT NOT NULL,
                    `directorRevision` INTEGER NOT NULL DEFAULT 1,
                    `identityRevisionSnapshot` INTEGER NOT NULL DEFAULT 0,
                    `origin` TEXT NOT NULL DEFAULT 'FOREGROUND',
                    `failReason` TEXT NOT NULL DEFAULT '',
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))"""
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ra_direction_plan_analysisId_module` ON `ra_direction_plan` (`analysisId`, `module`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_direction_plan_bookKey_chapterIndex` ON `ra_direction_plan` (`bookKey`, `chapterIndex`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_direction_line` (
                    `planId` TEXT NOT NULL, `segmentId` TEXT NOT NULL,
                    `emotionTag` TEXT NOT NULL DEFAULT '', `instruction` TEXT NOT NULL DEFAULT '',
                    `voiceStateHint` TEXT NOT NULL DEFAULT '',
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`planId`, `segmentId`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_direction_line_planId` ON `ra_direction_line` (`planId`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_direction_audio` (
                    `planId` TEXT NOT NULL, `idx` INTEGER NOT NULL, `type` TEXT NOT NULL,
                    `para` INTEGER NOT NULL DEFAULT 0, `frag` INTEGER NOT NULL DEFAULT 0,
                    `posRatio` REAL NOT NULL DEFAULT 0, `tag` TEXT NOT NULL DEFAULT '',
                    `desc` TEXT NOT NULL DEFAULT '', `delayMs` INTEGER NOT NULL DEFAULT 0,
                    `hold` INTEGER NOT NULL DEFAULT 0, `theme` TEXT NOT NULL DEFAULT '',
                    `scene` TEXT NOT NULL DEFAULT '', `mood` TEXT NOT NULL DEFAULT '',
                    `speed` TEXT NOT NULL DEFAULT '', `anchor` TEXT NOT NULL DEFAULT '',
                    `sceneKey` TEXT NOT NULL DEFAULT '',
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`planId`, `idx`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_direction_audio_planId` ON `ra_direction_audio` (`planId`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_direction_scene` (
                    `planId` TEXT NOT NULL, `sceneKey` TEXT NOT NULL, `sceneId` TEXT,
                    `fromPara` INTEGER NOT NULL DEFAULT 0, `toPara` INTEGER NOT NULL DEFAULT 0,
                    `location` TEXT NOT NULL DEFAULT '', `time` TEXT NOT NULL DEFAULT '',
                    `weather` TEXT NOT NULL DEFAULT '', `lighting` TEXT NOT NULL DEFAULT '',
                    `atmosphere` TEXT NOT NULL DEFAULT '', `soundscape` TEXT NOT NULL DEFAULT '',
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`planId`, `sceneKey`))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_direction_scene_planId` ON `ra_direction_scene` (`planId`)")
        }
    }

    /**
     * 115 → 116：先人后话·三阶段人物卡。
     *
     * - DROP 16 张旧身份/档案表，不保留空壳；
     * - 清空旧协议派生行；
     * - 重建精简 `ra_segment`（去 localSpeaker/confidence/voiceProfileId）、
     *   `ra_segment_override`（去 voiceProfileId）、
     *   `ra_chapter_slice`（去 s1Speaker/s1Emotion/s1Instruction/s1SoftFixed）、
     *   `ra_direction_line`（去 voiceStateHint）；
     * - 新建 7 张核心表；保留 ra_book_identity 与既有声景表结构。
     */
    val migration_115_116 = object : Migration(115, 116) {
        override fun migrate(db: SupportSQLiteDatabase) {
            listOf(
                "ra_local_speaker", "ra_local_mention", "ra_evidence",
                "ra_character", "ra_character_alias", "ra_attribute_obs",
                "ra_relation_obs", "ra_identity_link", "ra_identity_decision",
                "ra_character_redirect", "ra_voice_profile",
                "ra_archive_entry", "ra_archive_task", "ra_split_risk",
                "ra_archive_correction_task", "ra_archive_proposal",
            ).forEach { table -> db.execSQL("DROP TABLE IF EXISTS `$table`") }

            listOf(
                "ra_chapter_build", "ra_chapter_analysis", "ra_segment",
                "ra_stage_checkpoint", "ra_identity_event", "ra_user_override",
                "ra_direction_plan", "ra_direction_line", "ra_direction_audio",
                "ra_direction_scene", "ra_segment_override",
            ).forEach { table -> db.execSQL("DELETE FROM `$table`") }

            db.execSQL("DROP TABLE IF EXISTS `ra_segment`")
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_segment` (
                    `id` TEXT NOT NULL, `analysisId` TEXT NOT NULL, `bookKey` TEXT NOT NULL,
                    `chapterIndex` INTEGER NOT NULL, `paragraphIndex` INTEGER NOT NULL,
                    `start` INTEGER NOT NULL, `end` INTEGER NOT NULL,
                    `chapterPosition` INTEGER NOT NULL, `text` TEXT NOT NULL,
                    `roleType` TEXT NOT NULL, `seq` INTEGER NOT NULL DEFAULT 0,
                    `characterId` TEXT, `surfaceName` TEXT NOT NULL DEFAULT '',
                    `source` TEXT NOT NULL DEFAULT 'rule', `voiceEffect` TEXT NOT NULL DEFAULT '',
                    `sliceNoStart` INTEGER NOT NULL DEFAULT 0, `sliceNoEnd` INTEGER NOT NULL DEFAULT 0,
                    `sliceNosJson` TEXT NOT NULL DEFAULT '[]',
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_segment_analysisId` ON `ra_segment` (`analysisId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_segment_bookKey_chapterIndex_paragraphIndex` ON `ra_segment` (`bookKey`, `chapterIndex`, `paragraphIndex`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_segment_characterId` ON `ra_segment` (`characterId`)")

            db.execSQL("DROP TABLE IF EXISTS `ra_segment_override`")
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_segment_override` (
                    `bookKey` TEXT NOT NULL, `chapterIndex` INTEGER NOT NULL,
                    `paragraphIndex` INTEGER NOT NULL, `textHash` TEXT NOT NULL,
                    `characterId` TEXT, `narrator` INTEGER NOT NULL DEFAULT 0,
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`bookKey`, `chapterIndex`, `paragraphIndex`, `textHash`))""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_segment_override_characterId` ON `ra_segment_override` (`characterId`)")

            db.execSQL("DROP TABLE IF EXISTS `ra_chapter_slice`")
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_chapter_slice` (
                    `analysisId` TEXT NOT NULL, `bookKey` TEXT NOT NULL,
                    `chapterIndex` INTEGER NOT NULL, `sliceNo` INTEGER NOT NULL,
                    `paragraphIndex` INTEGER NOT NULL, `fragIndex` INTEGER NOT NULL,
                    `start` INTEGER NOT NULL, `end` INTEGER NOT NULL, `text` TEXT NOT NULL,
                    `splitterVersion` TEXT NOT NULL DEFAULT '', `contentHash` TEXT NOT NULL DEFAULT '',
                    `createdAt` INTEGER NOT NULL, PRIMARY KEY(`analysisId`, `sliceNo`))""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_chapter_slice_bookKey_chapterIndex` ON `ra_chapter_slice` (`bookKey`, `chapterIndex`)")

            db.execSQL("DROP TABLE IF EXISTS `ra_direction_line`")
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_direction_line` (
                    `planId` TEXT NOT NULL, `segmentId` TEXT NOT NULL,
                    `emotionTag` TEXT NOT NULL DEFAULT '', `instruction` TEXT NOT NULL DEFAULT '',
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`planId`, `segmentId`))""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_direction_line_planId` ON `ra_direction_line` (`planId`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_card` (
                    `internalId` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `cardId` TEXT NOT NULL,
                    `cardNumber` INTEGER NOT NULL, `displayName` TEXT NOT NULL,
                    `roleType` TEXT NOT NULL DEFAULT '核心', `gender` TEXT NOT NULL DEFAULT '男',
                    `ageBand` TEXT NOT NULL DEFAULT '青年', `aliasesJson` TEXT NOT NULL DEFAULT '[]',
                    `hasOpenDoubts` INTEGER NOT NULL DEFAULT 0, `cardDocumentJson` TEXT NOT NULL,
                    `firstChapter` INTEGER NOT NULL DEFAULT 0, `lastChapter` INTEGER NOT NULL DEFAULT 0,
                    `currentChapter` INTEGER NOT NULL DEFAULT 0, `appearanceCount` INTEGER NOT NULL DEFAULT 1,
                    `cardRevision` INTEGER NOT NULL DEFAULT 1, `portraitPath` TEXT NOT NULL DEFAULT '',
                    `userEdited` INTEGER NOT NULL DEFAULT 0, `status` TEXT NOT NULL DEFAULT 'ACTIVE',
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`internalId`))""",
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ra_card_bookKey_cardId` ON `ra_card` (`bookKey`, `cardId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_card_bookKey_status` ON `ra_card` (`bookKey`, `status`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_card_bookKey_displayName` ON `ra_card` (`bookKey`, `displayName`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_card_version` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `internalCardId` TEXT NOT NULL,
                    `cardId` TEXT NOT NULL, `chapterIndex` INTEGER NOT NULL, `cardBuildId` TEXT NOT NULL,
                    `displayName` TEXT NOT NULL, `roleType` TEXT NOT NULL, `gender` TEXT NOT NULL,
                    `ageBand` TEXT NOT NULL, `aliasesJson` TEXT NOT NULL DEFAULT '[]',
                    `hasOpenDoubts` INTEGER NOT NULL DEFAULT 0, `detailCount` INTEGER NOT NULL DEFAULT 0,
                    `cardDocumentJson` TEXT NOT NULL, `inputRevisionHash` TEXT NOT NULL DEFAULT '',
                    `isCurrent` INTEGER NOT NULL DEFAULT 1, `createdAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))""",
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ra_card_version_bookKey_internalCardId_chapterIndex_cardBuildId` ON `ra_card_version` (`bookKey`, `internalCardId`, `chapterIndex`, `cardBuildId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_card_version_bookKey_chapterIndex_isCurrent` ON `ra_card_version` (`bookKey`, `chapterIndex`, `isCurrent`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_chapter_cards` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `sourceKey` TEXT NOT NULL,
                    `chapterIndex` INTEGER NOT NULL, `contentHash` TEXT NOT NULL,
                    `cardBuildId` TEXT NOT NULL, `cardIdsJson` TEXT NOT NULL DEFAULT '[]',
                    `tempMapJson` TEXT NOT NULL DEFAULT '{}', `s1Fingerprint` TEXT NOT NULL DEFAULT '',
                    `s2Fingerprint` TEXT NOT NULL DEFAULT '', `status` TEXT NOT NULL,
                    `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))""",
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ra_chapter_cards_bookKey_sourceKey_chapterIndex_contentHash` ON `ra_chapter_cards` (`bookKey`, `sourceKey`, `chapterIndex`, `contentHash`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_chapter_cards_bookKey_chapterIndex` ON `ra_chapter_cards` (`bookKey`, `chapterIndex`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_card_link` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `lowCardId` TEXT NOT NULL,
                    `highCardId` TEXT NOT NULL, `reason` TEXT NOT NULL DEFAULT '',
                    `refsJson` TEXT NOT NULL DEFAULT '[]', `sourceChapter` INTEGER NOT NULL DEFAULT 0,
                    `source` TEXT NOT NULL DEFAULT 'ai', `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""",
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_ra_card_link_bookKey_lowCardId_highCardId` ON `ra_card_link` (`bookKey`, `lowCardId`, `highCardId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_card_link_bookKey_lowCardId` ON `ra_card_link` (`bookKey`, `lowCardId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_card_link_bookKey_highCardId` ON `ra_card_link` (`bookKey`, `highCardId`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_card_redirect` (
                    `fromCardId` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `toCardId` TEXT NOT NULL,
                    `reason` TEXT NOT NULL DEFAULT '', `source` TEXT NOT NULL DEFAULT 'ai',
                    `createdChapter` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL,
                    PRIMARY KEY(`fromCardId`))""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_card_redirect_bookKey_toCardId` ON `ra_card_redirect` (`bookKey`, `toCardId`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_card_voice` (
                    `internalCardId` TEXT NOT NULL, `bookKey` TEXT NOT NULL,
                    `voiceTag` TEXT NOT NULL DEFAULT '', `voiceEntryId` TEXT NOT NULL DEFAULT '',
                    `castingGender` TEXT NOT NULL DEFAULT '', `castingAge` TEXT NOT NULL DEFAULT '',
                    `castingRoleType` TEXT NOT NULL DEFAULT '', `voiceFromCardId` TEXT,
                    `voiceRevision` INTEGER NOT NULL DEFAULT 1, `locked` INTEGER NOT NULL DEFAULT 0,
                    `source` TEXT NOT NULL DEFAULT 'auto', `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`internalCardId`))""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_card_voice_bookKey_voiceTag` ON `ra_card_voice` (`bookKey`, `voiceTag`)")

            db.execSQL(
                """CREATE TABLE IF NOT EXISTS `ra_card_change` (
                    `id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `internalCardId` TEXT NOT NULL,
                    `chapterIndex` INTEGER NOT NULL, `op` TEXT NOT NULL,
                    `beforeJson` TEXT NOT NULL DEFAULT '{}', `afterJson` TEXT NOT NULL DEFAULT '{}',
                    `reason` TEXT NOT NULL DEFAULT '', `refsJson` TEXT NOT NULL DEFAULT '[]',
                    `source` TEXT NOT NULL DEFAULT 'ai', `modelId` TEXT NOT NULL DEFAULT '',
                    `requestKey` TEXT NOT NULL DEFAULT '', `revertedBy` TEXT NOT NULL DEFAULT '',
                    `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_card_change_bookKey_internalCardId_chapterIndex` ON `ra_card_change` (`bookKey`, `internalCardId`, `chapterIndex`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ra_card_change_bookKey_requestKey` ON `ra_card_change` (`bookKey`, `requestKey`)")
        }
    }

    val migration_116_117 = object : Migration(116, 117) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE `ra_book_visual_style` (
                    `id` TEXT NOT NULL PRIMARY KEY,
                    `bookKey` TEXT NOT NULL,
                    `effectiveChapter` INTEGER NOT NULL,
                    `styleCardId` TEXT NOT NULL,
                    `eraNote` TEXT NOT NULL,
                    `customArtSuffix` TEXT NOT NULL,
                    `dialogSkinOverride` TEXT NOT NULL,
                    `aspectMode` TEXT NOT NULL,
                    `source` TEXT NOT NULL,
                    `locked` INTEGER NOT NULL,
                    `reason` TEXT NOT NULL,
                    `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL
                )
            """.trimIndent())
            db.execSQL("CREATE UNIQUE INDEX `index_ra_book_visual_style_bookKey_source_effectiveChapter` ON `ra_book_visual_style` (`bookKey`, `source`, `effectiveChapter`)")
            db.execSQL("CREATE INDEX `index_ra_book_visual_style_bookKey_effectiveChapter` ON `ra_book_visual_style` (`bookKey`, `effectiveChapter`)")
            db.execSQL("""
                CREATE TABLE `ra_storyboard_shot` (
                    `id` TEXT NOT NULL PRIMARY KEY,
                    `planId` TEXT NOT NULL,
                    `analysisId` TEXT NOT NULL,
                    `bookKey` TEXT NOT NULL,
                    `chapterIndex` INTEGER NOT NULL,
                    `shotNo` INTEGER NOT NULL,
                    `startLine` INTEGER NOT NULL,
                    `endLine` INTEGER NOT NULL,
                    `startSlice` INTEGER NOT NULL,
                    `endSlice` INTEGER NOT NULL,
                    `shotType` TEXT NOT NULL,
                    `aspect` TEXT NOT NULL,
                    `sceneName` TEXT NOT NULL,
                    `camera` TEXT NOT NULL,
                    `transition` TEXT NOT NULL,
                    `moodColor` TEXT NOT NULL,
                    `presentCardIdsJson` TEXT NOT NULL,
                    `imagePrompt` TEXT NOT NULL,
                    `styleCardId` TEXT NOT NULL,
                    `status` TEXT NOT NULL,
                    `imagePath` TEXT NOT NULL,
                    `modelId` TEXT NOT NULL,
                    `failReason` TEXT NOT NULL,
                    `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL
                )
            """.trimIndent())
            db.execSQL("CREATE UNIQUE INDEX `index_ra_storyboard_shot_planId_shotNo` ON `ra_storyboard_shot` (`planId`, `shotNo`)")
            db.execSQL("CREATE INDEX `index_ra_storyboard_shot_bookKey_chapterIndex` ON `ra_storyboard_shot` (`bookKey`, `chapterIndex`)")
            db.execSQL("CREATE INDEX `index_ra_storyboard_shot_analysisId` ON `ra_storyboard_shot` (`analysisId`)")
            db.execSQL("""
                CREATE TABLE `ra_visual_asset` (
                    `id` TEXT NOT NULL PRIMARY KEY,
                    `bookKey` TEXT NOT NULL,
                    `kind` TEXT NOT NULL,
                    `internalCardId` TEXT NOT NULL,
                    `appearanceVersion` INTEGER NOT NULL,
                    `effectiveChapter` INTEGER NOT NULL,
                    `emotionBucket` TEXT NOT NULL,
                    `styleCardId` TEXT NOT NULL,
                    `changeSummary` TEXT NOT NULL,
                    `promptText` TEXT NOT NULL,
                    `referenceAssetId` TEXT,
                    `status` TEXT NOT NULL,
                    `filePath` TEXT NOT NULL,
                    `width` INTEGER NOT NULL,
                    `height` INTEGER NOT NULL,
                    `modelId` TEXT NOT NULL,
                    `source` TEXT NOT NULL,
                    `failReason` TEXT NOT NULL,
                    `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL
                )
            """.trimIndent())
            db.execSQL("CREATE UNIQUE INDEX `index_ra_visual_asset_bookKey_internalCardId_appearanceVersion_emotionBucket` ON `ra_visual_asset` (`bookKey`, `internalCardId`, `appearanceVersion`, `emotionBucket`)")
            db.execSQL("CREATE INDEX `index_ra_visual_asset_bookKey_internalCardId` ON `ra_visual_asset` (`bookKey`, `internalCardId`)")
            db.execSQL("CREATE INDEX `index_ra_visual_asset_bookKey_status` ON `ra_visual_asset` (`bookKey`, `status`)")
        }
    }

    val MIGRATION_118_119 = object : Migration(118, 119) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `ra_card_voice` ADD COLUMN `voiceMode` TEXT NOT NULL DEFAULT 'pool'")
            db.execSQL("ALTER TABLE `ra_card_voice` ADD COLUMN `localRefPath` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `ra_card_voice` ADD COLUMN `refTranscript` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `ra_card_voice` ADD COLUMN `cloudVoiceId` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `ra_card_voice` ADD COLUMN `designProviderId` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `ra_card_voice` ADD COLUMN `designModelId` TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE `ra_card_voice` ADD COLUMN `designPromptSnapshot` TEXT NOT NULL DEFAULT ''")
        }
    }

    val MIGRATION_117_118 = object : Migration(117, 118) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS `ra_scene`")
            db.execSQL("DROP TABLE IF EXISTS `ra_direction_scene`")
            db.execSQL("""
                CREATE TABLE `ra_book_visual_style_new` (
                    `id` TEXT NOT NULL PRIMARY KEY,
                    `bookKey` TEXT NOT NULL,
                    `effectiveChapter` INTEGER NOT NULL,
                    `styleCardId` TEXT NOT NULL,
                    `eraNote` TEXT NOT NULL,
                    `dialogSkinOverride` TEXT NOT NULL,
                    `aspectMode` TEXT NOT NULL,
                    `source` TEXT NOT NULL,
                    `locked` INTEGER NOT NULL,
                    `reason` TEXT NOT NULL,
                    `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL
                )
            """.trimIndent())
            val columns = "id, bookKey, effectiveChapter, styleCardId, eraNote, dialogSkinOverride, " +
                "aspectMode, source, locked, reason, createdAt, updatedAt"
            db.execSQL("INSERT INTO ra_book_visual_style_new ($columns) SELECT $columns FROM ra_book_visual_style")
            db.execSQL("DROP TABLE ra_book_visual_style")
            db.execSQL("ALTER TABLE ra_book_visual_style_new RENAME TO ra_book_visual_style")
            db.execSQL("CREATE UNIQUE INDEX `index_ra_book_visual_style_bookKey_source_effectiveChapter` ON `ra_book_visual_style` (`bookKey`, `source`, `effectiveChapter`)")
            db.execSQL("CREATE INDEX `index_ra_book_visual_style_bookKey_effectiveChapter` ON `ra_book_visual_style` (`bookKey`, `effectiveChapter`)")
        }
    }
}
