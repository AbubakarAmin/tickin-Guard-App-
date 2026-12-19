package com.tickin.guard

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

@Entity(tableName = "guard_settings")
data class GuardSettingsEntity(
    @PrimaryKey val id: Int = 1,
    val eventCode: String,
    val ticketPublicKey: String?,
    val maxEntries: Int,
    val exitScanning: Boolean,
    val allowOfflineAdmit: Boolean,
    val overrideHash: String?,
    val liveFrom: String?,
    val rosterRevision: Long,
    val rosterHash: String,
    val hostId: String?,
    val snapshotId: String,
    val cachedAt: String,
    val updatedAt: String
)

@Entity(tableName = "guard_tickets", indices = [Index(value = ["ticketNo"], unique = true)])
data class GuardTicketEntity(
    @PrimaryKey val id: String,
    val ticketNo: Int,
    val codeVersion: Int,
    val status: String,
    val classCode: String,
    val className: String,
    val rollNo: String,
    val name: String,
    val entryCount: Int,
    val inside: Boolean,
    val firstEntryAt: String?
)

@Entity(tableName = "guard_scans", indices = [Index(value = ["ticketId", "scannedAt"]), Index(value = ["hostSynced", "cloudSynced"])])
data class GuardScanEntity(
    @PrimaryKey val scanId: String,
    val qr: String,
    val ticketId: String?,
    val codeVersion: Int?,
    val ticketNo: Int?,
    val classCode: String?,
    val className: String?,
    val rollNo: String?,
    val name: String?,
    val firstEntryAt: String? = null,
    val firstEntryGate: String? = null,
    val direction: String,
    val accepted: Boolean?,
    val reason: String,
    val source: String,
    val snapshotId: String,
    val scannedAt: String,
    val hostSynced: Boolean,
    val cloudSynced: Boolean,
    val acknowledged: Boolean
)

@Dao
interface GuardDao {
    @Query("SELECT * FROM guard_settings WHERE id = 1")
    fun settings(): GuardSettingsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveSettings(settings: GuardSettingsEntity)

    @Query("SELECT * FROM guard_tickets WHERE id = :id")
    fun ticket(id: String): GuardTicketEntity?

    @Query("SELECT * FROM guard_tickets")
    fun tickets(): List<GuardTicketEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveTickets(tickets: List<GuardTicketEntity>)

    @Query("DELETE FROM guard_tickets")
    fun clearTickets()

    @Query("SELECT * FROM guard_scans WHERE scanId = :id")
    fun scan(id: String): GuardScanEntity?

    @Query("SELECT * FROM guard_scans WHERE acknowledged = 0 ORDER BY scannedAt DESC LIMIT 1")
    fun latestUnacknowledged(): GuardScanEntity?

    @Query("SELECT * FROM guard_scans WHERE ticketId = :ticketId ORDER BY scannedAt, scanId")
    fun scansForTicket(ticketId: String): List<GuardScanEntity>

    @Query("SELECT * FROM guard_scans WHERE hostSynced = 0 OR cloudSynced = 0 ORDER BY scannedAt LIMIT :limit")
    fun pendingSync(limit: Int): List<GuardScanEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveScan(scan: GuardScanEntity)

    @Query("UPDATE guard_scans SET acknowledged = 1 WHERE scanId = :id")
    fun acknowledge(id: String)

    @Query("UPDATE guard_scans SET hostSynced = 0 WHERE hostSynced = 1")
    fun markHostUnconfirmed()
}

@Database(entities = [GuardSettingsEntity::class, GuardTicketEntity::class, GuardScanEntity::class], version = 1, exportSchema = false)
abstract class GuardDatabase : RoomDatabase() {
    abstract fun dao(): GuardDao

    companion object {
        @Volatile private var instance: GuardDatabase? = null

        fun get(context: Context): GuardDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    GuardDatabase::class.java,
                    "tickin-guard.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .build()
                    .also { instance = it }
            }
    }
}
