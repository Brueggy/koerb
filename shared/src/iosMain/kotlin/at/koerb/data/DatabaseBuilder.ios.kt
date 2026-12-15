package at.koerb.data

import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSUserDomainMask

// Not compiled yet: needs Xcode (Phase 6).
fun koerbDatabaseBuilder(): RoomDatabase.Builder<KoerbDatabase> =
    Room.databaseBuilder<KoerbDatabase>(name = documentDirectory() + "/" + DATABASE_NAME)

@OptIn(ExperimentalForeignApi::class)
private fun documentDirectory(): String {
    val url = NSFileManager.defaultManager.URLForDirectory(
        directory = NSDocumentDirectory,
        inDomain = NSUserDomainMask,
        appropriateForURL = null,
        create = false,
        error = null,
    )
    return requireNotNull(url?.path) { "No documents directory" }
}
