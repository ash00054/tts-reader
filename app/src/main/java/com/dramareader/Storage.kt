package com.dramareader

import androidx.room.*

@Entity data class Progress(@PrimaryKey val bookId: String, val chapter: Int, val paragraph: Int)
@Entity(primaryKeys = ["bookId", "name"])
data class Voice(val bookId: String, val name: String, val gender: Gender, val archetype: Archetype,
                 val voiceId: String, val pitch: Float, val rate: Float)

@Dao interface ReaderDao {
    @Query("SELECT * FROM Progress WHERE bookId = :id") suspend fun progress(id: String): Progress?
    @Upsert suspend fun save(p: Progress)
    @Query("SELECT * FROM Voice WHERE bookId = :id") suspend fun voices(id: String): List<Voice>
    @Upsert suspend fun save(v: Voice)
}

@Database(entities = [Progress::class, Voice::class], version = 1, exportSchema = false)
abstract class ReaderDb : RoomDatabase() { abstract fun dao(): ReaderDao }
