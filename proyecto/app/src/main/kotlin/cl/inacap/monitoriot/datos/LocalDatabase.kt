package cl.inacap.monitoriot.datos

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import cl.inacap.monitoriot.BlindState
import cl.inacap.monitoriot.LightSample
import cl.inacap.monitoriot.seguridad.PasswordHasher

internal enum class UserRole(val dbValue: String, val label: String) {
    OPERATOR("operador", "operador"),
    OBSERVER("observador", "observador");

    companion object {
        fun fromDb(value: String): UserRole =
            if (value == OPERATOR.dbValue) OPERATOR else OBSERVER
    }
}

internal data class AuthenticatedUser(
    val username: String,
    val role: UserRole,
)

internal sealed interface RegisterOutcome {
    data class Created(val user: AuthenticatedUser) : RegisterOutcome
    data object InvalidInput : RegisterOutcome
    data object DuplicateUser : RegisterOutcome
}

internal data class StoredReading(
    val id: Long,
    val timestampMs: Long,
    val lightPercent: Int,
    val threshold: Int,
    val automatic: Boolean,
    val open: Boolean,
)

internal class LocalDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE usuarios (
                usuario TEXT PRIMARY KEY,
                sal BLOB NOT NULL,
                hash BLOB NOT NULL,
                rol TEXT NOT NULL CHECK(rol IN ('operador', 'observador'))
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE lecturas (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                momento INTEGER NOT NULL,
                luz INTEGER NOT NULL CHECK(luz BETWEEN 0 AND 100),
                umbral INTEGER NOT NULL CHECK(umbral BETWEEN 10 AND 90),
                automatico INTEGER NOT NULL CHECK(automatico IN (0, 1)),
                abierta INTEGER NOT NULL CHECK(abierta IN (0, 1))
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_lecturas_momento ON lecturas(momento DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun register(rawUsername: String, password: CharArray): RegisterOutcome {
        val username = rawUsername.trim()
        if (username.isEmpty() || username.length > MAX_USERNAME_LEN || password.size < MIN_PASSWORD_LEN) {
            return RegisterOutcome.InvalidInput
        }
        val salt = PasswordHasher.newSalt()
        val hash = PasswordHasher.hash(password, salt)
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val exists = db.rawQuery(
                "SELECT 1 FROM usuarios WHERE usuario = ? LIMIT 1",
                arrayOf(username),
            ).use { it.moveToFirst() }
            if (exists) return RegisterOutcome.DuplicateUser

            val hasAnyUser = db.rawQuery(
                "SELECT 1 FROM usuarios LIMIT 1",
                null,
            ).use { it.moveToFirst() }
            val role = if (hasAnyUser) UserRole.OBSERVER else UserRole.OPERATOR

            val values = ContentValues().apply {
                put("usuario", username)
                put("sal", salt)
                put("hash", hash)
                put("rol", role.dbValue)
            }
            val inserted = db.insertWithOnConflict("usuarios", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            if (inserted == -1L) {
                RegisterOutcome.DuplicateUser
            } else {
                db.setTransactionSuccessful()
                RegisterOutcome.Created(AuthenticatedUser(username, role))
            }
        } finally {
            hash.fill(0)
            db.endTransaction()
        }
    }

    fun authenticate(rawUsername: String, password: CharArray): AuthenticatedUser? {
        val username = rawUsername.trim()
        if (username.isEmpty() || password.isEmpty()) return null
        return readableDatabase.rawQuery(
            "SELECT sal, hash, rol FROM usuarios WHERE usuario = ?",
            arrayOf(username),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val salt = cursor.getBlob(0)
            val expectedHash = cursor.getBlob(1)
            val role = UserRole.fromDb(cursor.getString(2))
            if (PasswordHasher.verify(password, salt, expectedHash)) {
                AuthenticatedUser(username, role)
            } else {
                null
            }
        }
    }

    fun saveValidReading(state: BlindState, timestampMs: Long = System.currentTimeMillis()): Boolean {
        val light = (state.sample as? LightSample.Valid)?.percent ?: return false
        val values = ContentValues().apply {
            put("momento", timestampMs)
            put("luz", light)
            put("umbral", state.threshold)
            put("automatico", if (state.automatic) 1 else 0)
            put("abierta", if (state.open) 1 else 0)
        }
        return writableDatabase.insert("lecturas", null, values) != -1L
    }

    fun recentReadings(limit: Int = DEFAULT_HISTORY_LIMIT): List<StoredReading> {
        val safeLimit = limit.coerceIn(1, 500)
        return readableDatabase.rawQuery(
            """
            SELECT id, momento, luz, umbral, automatico, abierta
            FROM lecturas
            ORDER BY momento DESC, id DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(safeLimit.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        StoredReading(
                            id = cursor.getLong(0),
                            timestampMs = cursor.getLong(1),
                            lightPercent = cursor.getInt(2),
                            threshold = cursor.getInt(3),
                            automatic = cursor.getInt(4) == 1,
                            open = cursor.getInt(5) == 1,
                        ),
                    )
                }
            }
        }
    }

    fun countReadingsSince(sinceMs: Long): Int =
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM lecturas WHERE momento >= ?",
            arrayOf(sinceMs.toString()),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

    fun totalReadings(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM lecturas", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

    companion object {
        const val DB_NAME = "monitoriot.db"
        const val DB_VERSION = 1
        const val MIN_PASSWORD_LEN = 8
        const val MAX_USERNAME_LEN = 32
        const val DEFAULT_HISTORY_LIMIT = 60
    }
}