package com.jirocap.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ProjectEntity::class,
        SegmentEntity::class,
        RenderConfigEntity::class,
        VoiceProfileEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class JiroCapDatabase : RoomDatabase() {
    abstract fun projectDao(): ProjectDao
    abstract fun segmentDao(): SegmentDao
    abstract fun renderConfigDao(): RenderConfigDao
    abstract fun voiceProfileDao(): VoiceProfileDao

    companion object {
        @Volatile
        private var INSTANCE: JiroCapDatabase? = null

        fun getInstance(context: Context): JiroCapDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    JiroCapDatabase::class.java,
                    "jirocap_studio.db"
                ).fallbackToDestructiveMigration().build().also { INSTANCE = it }
            }
    }
}
