package app.universal.patch.manager.data.room.selection

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import app.universal.patch.manager.data.room.bundles.PatchBundleEntity

@Entity(
    tableName = "patch_selections",
    foreignKeys = [ForeignKey(
        PatchBundleEntity::class,
        parentColumns = ["uid"],
        childColumns = ["patch_bundle"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index(value = ["patch_bundle", "package_name"], unique = true)]
)
data class PatchSelection(
    @PrimaryKey val uid: Int,
    @ColumnInfo(name = "patch_bundle") val patchBundle: Int,
    @ColumnInfo(name = "package_name") val packageName: String,
    @field:TypeConverters(EditedBuildsConverter::class)
    @ColumnInfo(name = "edited_builds", defaultValue = "'[]'") val editedBuilds: Set<String> = emptySet(),
)

class EditedBuildsConverter {
    @TypeConverter fun encode(builds: Set<String>): String = Json.encodeToString(builds)
    @TypeConverter fun decode(value: String): Set<String> = Json.decodeFromString(value)
}