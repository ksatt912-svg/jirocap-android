package com.jirocap.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ProjectDao {
    @Query("SELECT * FROM projects ORDER BY updatedAtMs DESC")
    fun observeAll(): Flow<List<ProjectEntity>>

    @Query("SELECT * FROM projects WHERE id = :projectId LIMIT 1")
    fun observeById(projectId: String): Flow<ProjectEntity?>

    @Query("SELECT * FROM projects WHERE id = :projectId LIMIT 1")
    suspend fun getById(projectId: String): ProjectEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(project: ProjectEntity)

    @Update
    suspend fun update(project: ProjectEntity)

    @Query("DELETE FROM projects WHERE id = :projectId")
    suspend fun deleteById(projectId: String)
}

@Dao
interface SegmentDao {
    @Query("SELECT * FROM segments WHERE projectId = :projectId ORDER BY orderIndex ASC")
    fun observeByProject(projectId: String): Flow<List<SegmentEntity>>

    @Query("SELECT * FROM segments WHERE projectId = :projectId ORDER BY orderIndex ASC")
    suspend fun getByProject(projectId: String): List<SegmentEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(segments: List<SegmentEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(segment: SegmentEntity)

    @Query("DELETE FROM segments WHERE projectId = :projectId")
    suspend fun deleteByProject(projectId: String)

    @Transaction
    suspend fun replaceProjectSegments(projectId: String, segments: List<SegmentEntity>) {
        deleteByProject(projectId)
        upsertAll(segments)
    }
}

@Dao
interface RenderConfigDao {
    @Query("SELECT * FROM render_configs WHERE projectId = :projectId LIMIT 1")
    fun observeByProject(projectId: String): Flow<RenderConfigEntity?>

    @Query("SELECT * FROM render_configs WHERE projectId = :projectId LIMIT 1")
    suspend fun getByProject(projectId: String): RenderConfigEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(config: RenderConfigEntity)
}

@Dao
interface VoiceProfileDao {
    @Query("SELECT * FROM voice_profiles ORDER BY engineId ASC, displayName ASC")
    fun observeAll(): Flow<List<VoiceProfileEntity>>

    @Query("SELECT * FROM voice_profiles ORDER BY engineId ASC, displayName ASC")
    suspend fun getAll(): List<VoiceProfileEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(profiles: List<VoiceProfileEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: VoiceProfileEntity)

    @Query("DELETE FROM voice_profiles WHERE id = :id")
    suspend fun deleteById(id: String)
}
