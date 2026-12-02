package jeeptrack.driver

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import jeeptrack.protocol.Report

/** Outbox rows survive an app or phone restart. Sent rows are kept (sent = 1); pruning is not implemented yet. */
class SqliteOutboxStore(context: Context) : SQLiteOpenHelper(context, "outbox.db", null, 1), OutboxStore {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE outbox (
                seq INTEGER PRIMARY KEY, jeep_id INTEGER NOT NULL, ts INTEGER NOT NULL,
                lat_e7 INTEGER NOT NULL, lon_e7 INTEGER NOT NULL, speed_cms INTEGER NOT NULL,
                heading_cdeg INTEGER NOT NULL, accuracy_dm INTEGER NOT NULL, flags INTEGER NOT NULL,
                sent INTEGER NOT NULL DEFAULT 0)""",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    @Synchronized
    override fun add(r: Report) {
        val v = ContentValues().apply {
            put("seq", r.seq); put("jeep_id", r.jeepId); put("ts", r.ts)
            put("lat_e7", r.latE7); put("lon_e7", r.lonE7); put("speed_cms", r.speedCms)
            put("heading_cdeg", r.headingCdeg); put("accuracy_dm", r.accuracyDm); put("flags", r.flags)
        }
        writableDatabase.insertWithOnConflict("outbox", null, v, SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized
    override fun markSent(seq: Long) {
        writableDatabase.execSQL("UPDATE outbox SET sent = 1 WHERE seq = ?", arrayOf<Any>(seq))
    }

    @Synchronized
    override fun unsent(): List<Report> {
        val out = ArrayList<Report>()
        readableDatabase.rawQuery(
            "SELECT seq, jeep_id, ts, lat_e7, lon_e7, speed_cms, heading_cdeg, accuracy_dm, flags FROM outbox WHERE sent = 0 ORDER BY seq",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(Report(1, c.getInt(1), c.getLong(0), c.getLong(2), c.getInt(3), c.getInt(4), c.getInt(5), c.getInt(6), c.getInt(7), c.getInt(8)))
            }
        }
        return out
    }
}
