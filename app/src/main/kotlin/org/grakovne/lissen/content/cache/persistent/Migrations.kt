package org.grakovne.lissen.content.cache.persistent

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.squareup.moshi.Types
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.persistent.entity.BookAuthorDto
import org.grakovne.lissen.domain.BookmarkPayload
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType

val MIGRATION_1_2 =
  object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE detailed_books RENAME TO detailed_books_old")

      db.execSQL(
        """
        CREATE TABLE detailed_books (
            id TEXT NOT NULL PRIMARY KEY,
            title TEXT NOT NULL,
            author TEXT,
            duration INTEGER NOT NULL
        )
        """.trimIndent(),
      )

      db.execSQL(
        """
        INSERT INTO detailed_books (id, title, author, duration)
        SELECT id, title, author, duration FROM detailed_books_old
        """.trimIndent(),
      )

      db.execSQL("DROP TABLE detailed_books_old")
    }
  }

val MIGRATION_2_3 =
  object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE libraries ADD COLUMN type TEXT")

      db.execSQL(
        """
        UPDATE libraries
        SET type = '${LibraryType.LIBRARY.name}'
        """.trimIndent(),
      )

      db.execSQL(
        """
        CREATE TABLE libraries_new (
            id TEXT NOT NULL PRIMARY KEY,
            title TEXT NOT NULL,
            type TEXT NOT NULL
        )
        """.trimIndent(),
      )

      db.execSQL(
        """
        INSERT INTO libraries_new (id, title, type)
        SELECT id, title, type FROM libraries
        """.trimIndent(),
      )

      db.execSQL("DROP TABLE libraries")
      db.execSQL("ALTER TABLE libraries_new RENAME TO libraries")
    }
  }

val MIGRATION_3_4 =
  object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE detailed_books ADD COLUMN libraryId TEXT")

      db.execSQL(
        """
        UPDATE detailed_books
        SET libraryId = NULL
        """.trimIndent(),
      )
    }
  }

val MIGRATION_4_5 =
  object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE book_chapters ADD COLUMN isCached INTEGER NOT NULL DEFAULT 0")

      db.execSQL(
        """
        UPDATE book_chapters
        SET isCached = 1
        """.trimIndent(),
      )
    }
  }

val MIGRATION_5_6 =
  object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE detailed_books ADD COLUMN year TEXT")
      db.execSQL("ALTER TABLE detailed_books ADD COLUMN abstract TEXT")
      db.execSQL("ALTER TABLE detailed_books ADD COLUMN publisher TEXT")
    }
  }

val MIGRATION_6_7 =
  object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE detailed_books ADD COLUMN subtitle TEXT")
    }
  }

val MIGRATION_7_8 =
  object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL(
        """
        CREATE TABLE book_series (
            id TEXT NOT NULL PRIMARY KEY,
            bookId TEXT NOT NULL,
            serialNumber INTEGER NOT NULL,
            name TEXT NOT NULL,
            FOREIGN KEY (bookId) REFERENCES detailed_books(id) ON DELETE CASCADE
        )
        """.trimIndent(),
      )

      db.execSQL("CREATE INDEX index_book_series_bookId ON book_series(bookId)")
    }
  }

val MIGRATION_8_9 =
  object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL(
        """
        CREATE TABLE book_series_new (
            id TEXT NOT NULL PRIMARY KEY,
            bookId TEXT NOT NULL,
            serialNumber TEXT,
            name TEXT NOT NULL,
            FOREIGN KEY (bookId) REFERENCES detailed_books(id) ON DELETE CASCADE
        )
        """.trimIndent(),
      )

      db.execSQL(
        """
        INSERT INTO book_series_new (id, bookId, serialNumber, name)
        SELECT id, bookId, serialNumber, name FROM book_series
        """.trimIndent(),
      )

      db.execSQL("DROP TABLE book_series")
      db.execSQL("ALTER TABLE book_series_new RENAME TO book_series")
      db.execSQL("CREATE INDEX index_book_series_bookId ON book_series(bookId)")
    }
  }

val MIGRATION_9_10 =
  object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("DROP TABLE IF EXISTS book_series")
      db.execSQL("ALTER TABLE detailed_books ADD COLUMN seriesJson TEXT")
    }
  }

val MIGRATION_10_11 =
  object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
      val now = System.currentTimeMillis() / 1000

      db.execSQL(
        """
        CREATE TABLE detailed_books_new (
            id TEXT NOT NULL PRIMARY KEY,
            title TEXT NOT NULL,
            author TEXT,
            duration INTEGER NOT NULL,
            abstract TEXT,
            subtitle TEXT,
            year TEXT,
            libraryId TEXT,
            publisher TEXT,
            seriesJson TEXT,
            createdAt INTEGER NOT NULL
        )
        """.trimIndent(),
      )

      db.execSQL(
        """
        INSERT INTO detailed_books_new (
            id, title, author, duration, abstract, subtitle, year, libraryId, publisher, seriesJson, createdAt
        )
        SELECT
            id, title, author, duration, abstract, subtitle, year, libraryId, publisher, seriesJson, $now
        FROM detailed_books
        """.trimIndent(),
      )

      db.execSQL("DROP TABLE detailed_books")
      db.execSQL("ALTER TABLE detailed_books_new RENAME TO detailed_books")
    }
  }

val MIGRATION_11_12 =
  object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
      val now = System.currentTimeMillis() / 1000

      db.execSQL(
        """
        CREATE TABLE detailed_books_new (
            id TEXT NOT NULL PRIMARY KEY,
            title TEXT NOT NULL,
            author TEXT,
            duration INTEGER NOT NULL,
            abstract TEXT,
            subtitle TEXT,
            year TEXT,
            libraryId TEXT,
            publisher TEXT,
            seriesJson TEXT,
            createdAt INTEGER NOT NULL,
            updatedAt INTEGER NOT NULL
        )
        """.trimIndent(),
      )

      db.execSQL(
        """
        INSERT INTO detailed_books_new (
            id, title, author, duration, abstract, subtitle, year, libraryId, publisher, seriesJson, createdAt, updatedAt
        )
        SELECT
            id, title, author, duration, abstract, subtitle, year, libraryId, publisher, seriesJson, createdAt, $now
        FROM detailed_books
        """.trimIndent(),
      )

      db.execSQL("DROP TABLE detailed_books")
      db.execSQL("ALTER TABLE detailed_books_new RENAME TO detailed_books")
    }
  }

val MIGRATION_12_13 =
  object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE detailed_books ADD COLUMN narrator TEXT")
    }
  }

val MIGRATION_13_14 =
  object : Migration(13, 14) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE detailed_books ADD COLUMN seriesNames TEXT")
    }
  }

val MIGRATION_14_15 =
  object : Migration(14, 15) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS cached_bookmark (
            id TEXT NOT NULL PRIMARY KEY,
            title TEXT NOT NULL,
            libraryItemId TEXT NOT NULL,
            createdAt INTEGER NOT NULL,
            totalPosition INTEGER NOT NULL
        )
        """.trimIndent(),
      )

      db.execSQL("CREATE INDEX IF NOT EXISTS index_cached_bookmark_libraryItemId ON cached_bookmark(libraryItemId)")
      db.execSQL("CREATE INDEX IF NOT EXISTS index_cached_bookmark_createdAt ON cached_bookmark(createdAt)")
    }
  }

val MIGRATION_15_16 =
  object : Migration(15, 16) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL(
        """
        ALTER TABLE cached_bookmark
        ADD COLUMN syncState INTEGER NOT NULL DEFAULT 0
        """.trimIndent(),
      )
    }
  }

val MIGRATION_16_17 =
  object : Migration(16, 17) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL(
        """
        CREATE TABLE media_progress_new (
            bookId TEXT NOT NULL,
            currentTime REAL NOT NULL,
            isFinished INTEGER NOT NULL,
            lastUpdate INTEGER NOT NULL,
            PRIMARY KEY(bookId)
        )
        """.trimIndent(),
      )

      db.execSQL(
        """
        INSERT INTO media_progress_new (bookId, currentTime, isFinished, lastUpdate)
        SELECT mp.bookId, mp.currentTime, mp.isFinished, mp.lastUpdate
        FROM media_progress mp
        WHERE EXISTS (
          SELECT 1 FROM detailed_books b WHERE b.id = mp.bookId
        )
        """.trimIndent(),
      )

      db.execSQL("DROP TABLE media_progress")
      db.execSQL("ALTER TABLE media_progress_new RENAME TO media_progress")
      db.execSQL("CREATE INDEX IF NOT EXISTS index_media_progress_bookId ON media_progress(bookId)")
    }
  }

val MIGRATION_17_18 =
  object : Migration(17, 18) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE book_files ADD COLUMN size INTEGER NOT NULL DEFAULT 0")
    }
  }

val MIGRATION_18_19 =
  object : Migration(18, 19) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE detailed_books ADD COLUMN seriesId TEXT")
    }
  }

val MIGRATION_19_20 =
  object : Migration(19, 20) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE detailed_books ADD COLUMN authorsJson TEXT")

      val type = Types.newParameterizedType(List::class.java, BookAuthorDto::class.java)
      val adapter = moshi.adapter<List<BookAuthorDto>>(type)

      db.query("SELECT id, author FROM detailed_books WHERE author IS NOT NULL AND author <> ''").use { cursor ->
        val idIndex = cursor.getColumnIndexOrThrow("id")
        val authorIndex = cursor.getColumnIndexOrThrow("author")

        while (cursor.moveToNext()) {
          val authors =
            cursor
              .getString(authorIndex)
              .split(",")
              .map { it.trim() }
              .filter { it.isNotEmpty() }
              .map { BookAuthorDto(id = "", name = it) }

          if (authors.isEmpty()) {
            continue
          }

          db.execSQL(
            "UPDATE detailed_books SET authorsJson = ? WHERE id = ?",
            arrayOf(adapter.toJson(authors), cursor.getString(idIndex)),
          )
        }
      }
    }
  }

val MIGRATION_20_21 =
  object : Migration(20, 21) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("CREATE INDEX IF NOT EXISTS index_detailed_books_libraryId ON detailed_books(libraryId)")
      db.execSQL("CREATE INDEX IF NOT EXISTS index_detailed_books_seriesId ON detailed_books(seriesId)")
    }
  }

val MIGRATION_21_22 =
  object : Migration(21, 22) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL(
        """
        DELETE FROM book_chapters
        WHERE id NOT IN (
          SELECT MAX(id) FROM book_chapters GROUP BY bookId, bookChapterId
        )
        """.trimIndent(),
      )
      db.execSQL(
        """
        DELETE FROM book_files
        WHERE id NOT IN (
          SELECT MAX(id) FROM book_files GROUP BY bookId, bookFileId
        )
        """.trimIndent(),
      )

      db.execSQL("ALTER TABLE book_chapters ADD COLUMN chapterIndex INTEGER NOT NULL DEFAULT 0")
      db.execSQL("ALTER TABLE book_chapters ADD COLUMN publishedAt INTEGER")
      db.execSQL("ALTER TABLE book_chapters ADD COLUMN season TEXT")
      db.execSQL("ALTER TABLE book_chapters ADD COLUMN episode TEXT")
      db.execSQL("ALTER TABLE book_chapters ADD COLUMN fileName TEXT")
      db.execSQL("ALTER TABLE book_files ADD COLUMN fileIndex INTEGER NOT NULL DEFAULT 0")

      db.execSQL(
        """
        UPDATE book_chapters SET chapterIndex = (
          SELECT COUNT(*) FROM book_chapters other
          WHERE other.bookId = book_chapters.bookId AND other.id < book_chapters.id
        )
        """.trimIndent(),
      )
      db.execSQL(
        """
        UPDATE book_files SET fileIndex = (
          SELECT COUNT(*) FROM book_files other
          WHERE other.bookId = book_files.bookId AND other.id < book_files.id
        )
        """.trimIndent(),
      )
    }
  }

val MIGRATION_22_23 =
  object : Migration(22, 23) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL(
        """
        CREATE TABLE offline_playback_session (
            id TEXT NOT NULL PRIMARY KEY,
            libraryItemId TEXT NOT NULL,
            episodeId TEXT,
            libraryType TEXT NOT NULL,
            displayTitle TEXT NOT NULL,
            displayAuthor TEXT,
            duration REAL NOT NULL,
            startTime REAL NOT NULL,
            currentTime REAL NOT NULL,
            timeListening REAL NOT NULL,
            startedAt INTEGER NOT NULL,
            updatedAt INTEGER NOT NULL
        )
        """.trimIndent(),
      )
    }
  }

val MIGRATION_23_24 =
  object : Migration(23, 24) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("UPDATE libraries SET type = 'LIBRARY' WHERE type = 'UNKNOWN'")
      db.execSQL("UPDATE offline_playback_session SET libraryType = 'LIBRARY' WHERE libraryType = 'UNKNOWN'")
    }
  }

val MIGRATION_24_25 =
  object : Migration(24, 25) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS book_genres (
            bookId TEXT NOT NULL,
            genre TEXT NOT NULL,
            PRIMARY KEY(bookId, genre),
            FOREIGN KEY(bookId) REFERENCES detailed_books(id) ON UPDATE NO ACTION ON DELETE CASCADE
        )
        """.trimIndent(),
      )
      db.execSQL("CREATE INDEX IF NOT EXISTS index_book_genres_genre ON book_genres (genre)")
    }
  }

val MIGRATION_25_26 =
  object : Migration(25, 26) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS book_playlists (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            bookId TEXT NOT NULL,
            playlistId TEXT NOT NULL,
            playlistName TEXT NOT NULL,
            episodeId TEXT,
            position INTEGER NOT NULL,
            FOREIGN KEY(bookId) REFERENCES detailed_books(id) ON UPDATE NO ACTION ON DELETE CASCADE
        )
        """.trimIndent(),
      )
      db.execSQL("CREATE INDEX IF NOT EXISTS index_book_playlists_bookId ON book_playlists (bookId)")
      db.execSQL("CREATE INDEX IF NOT EXISTS index_book_playlists_playlistId ON book_playlists (playlistId)")
    }
  }

val MIGRATION_26_27 =
  object : Migration(26, 27) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE media_progress ADD COLUMN progressId TEXT DEFAULT NULL")

      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS pending_actions (
            id TEXT NOT NULL PRIMARY KEY,
            type TEXT NOT NULL,
            payload TEXT NOT NULL,
            createdAt INTEGER NOT NULL,
            updatedAt INTEGER NOT NULL,
            attempts INTEGER NOT NULL,
            lastError TEXT,
            state TEXT NOT NULL
        )
        """.trimIndent(),
      )
      db.execSQL("CREATE INDEX IF NOT EXISTS index_pending_actions_type ON pending_actions (type)")
      db.execSQL("CREATE INDEX IF NOT EXISTS index_pending_actions_state ON pending_actions (state)")

      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS download_queue (
            itemId TEXT NOT NULL PRIMARY KEY,
            title TEXT NOT NULL,
            seriesId TEXT,
            seriesTitle TEXT,
            optionId TEXT NOT NULL,
            currentPosition REAL NOT NULL,
            libraryId TEXT,
            libraryType TEXT,
            state TEXT NOT NULL,
            sequential INTEGER NOT NULL,
            bytesDone INTEGER NOT NULL,
            bytesTotal INTEGER NOT NULL,
            attempts INTEGER NOT NULL,
            lastError TEXT,
            enqueuedAt INTEGER NOT NULL,
            updatedAt INTEGER NOT NULL
        )
        """.trimIndent(),
      )
      db.execSQL("CREATE INDEX IF NOT EXISTS index_download_queue_seriesId ON download_queue (seriesId)")

      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS catalog_books (
            id TEXT NOT NULL PRIMARY KEY,
            title TEXT NOT NULL,
            subtitle TEXT,
            author TEXT,
            narrator TEXT,
            publisher TEXT,
            year TEXT,
            description TEXT,
            duration REAL NOT NULL,
            libraryId TEXT,
            seriesJson TEXT,
            seriesNames TEXT,
            seriesId TEXT,
            genresJson TEXT,
            addedAt INTEGER NOT NULL,
            updatedAt INTEGER NOT NULL,
            syncedAt INTEGER NOT NULL
        )
        """.trimIndent(),
      )
      db.execSQL("CREATE INDEX IF NOT EXISTS index_catalog_books_libraryId ON catalog_books (libraryId)")
      db.execSQL("CREATE INDEX IF NOT EXISTS index_catalog_books_seriesId ON catalog_books (seriesId)")
      db.execSQL("CREATE INDEX IF NOT EXISTS index_catalog_books_libraryId_title ON catalog_books (libraryId, title)")
      db.execSQL("CREATE INDEX IF NOT EXISTS index_catalog_books_libraryId_author ON catalog_books (libraryId, author)")

      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS catalog_book_series (
            bookId TEXT NOT NULL,
            seriesId TEXT NOT NULL,
            sequence TEXT,
            PRIMARY KEY(bookId, seriesId)
        )
        """.trimIndent(),
      )
      db.execSQL("CREATE INDEX IF NOT EXISTS index_catalog_book_series_seriesId ON catalog_book_series (seriesId)")

      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS catalog_series (
            id TEXT NOT NULL PRIMARY KEY,
            libraryId TEXT,
            name TEXT NOT NULL,
            author TEXT,
            bookCount INTEGER NOT NULL,
            coverItemIds TEXT,
            description TEXT,
            addedAt INTEGER NOT NULL,
            updatedAt INTEGER NOT NULL
        )
        """.trimIndent(),
      )
      db.execSQL("CREATE INDEX IF NOT EXISTS index_catalog_series_libraryId ON catalog_series (libraryId)")

      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS catalog_state (
            libraryId TEXT NOT NULL PRIMARY KEY,
            lastSyncedAt INTEGER NOT NULL
        )
        """.trimIndent(),
      )

      val offlineSessionAdapter = moshi.adapter(OfflineSession::class.java)
      db
        .query(
          """
          SELECT id, libraryItemId, episodeId, libraryType, displayTitle, displayAuthor,
                 duration, startTime, currentTime, timeListening, startedAt, updatedAt
          FROM offline_playback_session
          """.trimIndent(),
        ).use { cursor ->
          while (cursor.moveToNext()) {
            val sessionId = cursor.getString(0)
            val startedAt = cursor.getLong(10)
            val updatedAt = cursor.getLong(11)
            val session =
              OfflineSession(
                id = sessionId,
                libraryItemId = cursor.getString(1),
                episodeId = if (cursor.isNull(2)) null else cursor.getString(2),
                libraryType =
                  runCatching { LibraryType.valueOf(cursor.getString(3)) }
                    .getOrDefault(LibraryType.LIBRARY),
                displayTitle = cursor.getString(4),
                displayAuthor = if (cursor.isNull(5)) null else cursor.getString(5),
                duration = cursor.getDouble(6),
                startTime = cursor.getDouble(7),
                currentTime = cursor.getDouble(8),
                timeListening = cursor.getDouble(9),
                startedAt = startedAt,
                updatedAt = updatedAt,
              )

            db.execSQL(
              """
              INSERT OR REPLACE INTO pending_actions (id, type, payload, createdAt, updatedAt, attempts, lastError, state)
              VALUES (?, ?, ?, ?, ?, ?, ?, ?)
              """.trimIndent(),
              arrayOf<Any?>(
                PendingActionRepository.offlineSessionActionId(sessionId),
                PendingActionType.OFFLINE_SESSION.name,
                offlineSessionAdapter.toJson(session),
                startedAt,
                updatedAt,
                0,
                null,
                PendingActionState.PENDING.name,
              ),
            )
          }
        }

      val bookmarkAdapter = moshi.adapter(BookmarkPayload::class.java)
      db
        .query(
          """
          SELECT title, libraryItemId, createdAt, totalPosition, syncState
          FROM cached_bookmark
          WHERE syncState IN (2, 3)
          """.trimIndent(),
        ).use { cursor ->
          while (cursor.moveToNext()) {
            val title = cursor.getString(0)
            val libraryItemId = cursor.getString(1)
            val createdAt = cursor.getLong(2)
            val totalPosition = cursor.getLong(3)
            val syncState = cursor.getInt(4)

            val (actionId, actionType) =
              when (syncState) {
                2 -> {
                  PendingActionRepository.bookmarkCreateActionId(libraryItemId, totalPosition) to
                    PendingActionType.BOOKMARK_CREATE.name
                }

                else -> {
                  PendingActionRepository.bookmarkDeleteActionId(libraryItemId, totalPosition) to
                    PendingActionType.BOOKMARK_DELETE.name
                }
              }

            val payload =
              BookmarkPayload(
                libraryItemId = libraryItemId,
                title = title,
                totalPosition = totalPosition.toDouble(),
                createdAt = createdAt,
              )

            db.execSQL(
              """
              INSERT OR REPLACE INTO pending_actions (id, type, payload, createdAt, updatedAt, attempts, lastError, state)
              VALUES (?, ?, ?, ?, ?, ?, ?, ?)
              """.trimIndent(),
              arrayOf<Any?>(
                actionId,
                actionType,
                bookmarkAdapter.toJson(payload),
                createdAt,
                createdAt,
                0,
                null,
                PendingActionState.PENDING.name,
              ),
            )
          }
        }

      db.execSQL("DROP TABLE offline_playback_session")
    }
  }

val MIGRATION_27_28 =
  object : Migration(27, 28) {
    override fun migrate(db: SupportSQLiteDatabase) {
      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS cached_finished_mark (
            libraryItemId TEXT NOT NULL PRIMARY KEY,
            currentTime REAL NOT NULL,
            duration REAL NOT NULL,
            markedAt INTEGER NOT NULL,
            syncState TEXT NOT NULL
        )
        """.trimIndent(),
      )
    }
  }
