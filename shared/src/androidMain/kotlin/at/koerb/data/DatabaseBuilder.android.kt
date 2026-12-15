package at.koerb.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase

fun koerbDatabaseBuilder(context: Context): RoomDatabase.Builder<KoerbDatabase> {
    val app = context.applicationContext
    return Room.databaseBuilder<KoerbDatabase>(
        context = app,
        name = app.getDatabasePath(DATABASE_NAME).absolutePath,
    )
}
