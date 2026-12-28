package io.nekohasekai.sfa.database

import android.os.Parcelable
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.parcelize.Parcelize

@Entity(tableName = "overrides")
@Parcelize
class OverrideItem(
    @PrimaryKey(autoGenerate = true) var id: Long = 0L,
    var userOrder: Long = 0L,
    var name: String = "",
    var type: String = TYPE_JS,
    var enabled: Boolean = true,
    var scopeProfileId: Long = SCOPE_GLOBAL,
    var path: String = "",
    var remoteUrl: String = "",
    var autoUpdate: Boolean = false,
    var updateViaProxy: Boolean = false,
    var lastUpdated: Long = 0L,
    var scriptOptionsJson: String = "{}",
) : Parcelable {
    fun copy(
        id: Long = this.id,
        userOrder: Long = this.userOrder,
        name: String = this.name,
        type: String = this.type,
        enabled: Boolean = this.enabled,
        scopeProfileId: Long = this.scopeProfileId,
        path: String = this.path,
        remoteUrl: String = this.remoteUrl,
        autoUpdate: Boolean = this.autoUpdate,
        updateViaProxy: Boolean = this.updateViaProxy,
        lastUpdated: Long = this.lastUpdated,
        scriptOptionsJson: String = this.scriptOptionsJson,
    ): OverrideItem = OverrideItem(
        id = id,
        userOrder = userOrder,
        name = name,
        type = type,
        enabled = enabled,
        scopeProfileId = scopeProfileId,
        path = path,
        remoteUrl = remoteUrl,
        autoUpdate = autoUpdate,
        updateViaProxy = updateViaProxy,
        lastUpdated = lastUpdated,
        scriptOptionsJson = scriptOptionsJson,
    )

    companion object {
        const val TYPE_JS = "js"
        const val TYPE_YAML = "yaml"
        const val TYPE_JSON = "json"
        const val SCOPE_GLOBAL = -1L
    }

    @androidx.room.Dao
    interface Dao {
        @Insert
        fun insert(item: OverrideItem): Long

        @Update
        fun update(item: OverrideItem): Int

        @Update
        fun update(items: List<OverrideItem>): Int

        @Delete
        fun delete(item: OverrideItem): Int

        @Query("SELECT * FROM overrides WHERE id = :id")
        fun get(id: Long): OverrideItem?

        @Query("SELECT * FROM overrides ORDER BY userOrder ASC, id ASC")
        fun list(): List<OverrideItem>

        @Query("SELECT * FROM overrides WHERE enabled = 1 AND (scopeProfileId = -1 OR scopeProfileId = :profileId) ORDER BY userOrder ASC, id ASC")
        fun listEnabledForProfile(profileId: Long): List<OverrideItem>

        @Query("SELECT MAX(userOrder) + 1 FROM overrides")
        fun nextOrder(): Long?
    }
}
