package com.lumen.player.data

import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.util.Log
import androidx.room.withTransaction
import com.lumen.player.core.db.LumenDatabase
import com.lumen.player.core.db.TrackEntity
import com.lumen.player.core.storage.LumenPaths
import com.lumen.player.core.storage.SnapshotManager
import com.lumen.player.core.util.normalize
import com.lumen.player.download.analyseAudio
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

data class FolderUsage(val name: String, val bytes: Long, val files: Int)

data class CheckResult(val missing: List<TrackEntity>, val orphans: List<File>) {
    val clean get() = missing.isEmpty() && orphans.isEmpty()
}

// storage usage, "Check library", restore, reset statistics and log export
@Singleton
class LibraryMaintenance @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: LumenDatabase,
    private val paths: LumenPaths,
    private val tracks: TrackRepository,
) {
    suspend fun usage(): List<FolderUsage> = withContext(Dispatchers.IO) {
        LumenPaths.FOLDERS.map { name ->
            val files = File(paths.root, name).walkTopDown().filter { it.isFile }.toList()
            FolderUsage(name, files.sumOf { it.length() }, files.size)
        }
    }

    fun freeBytes(): Long = paths.root.usableSpace

    suspend fun check(): CheckResult = withContext(Dispatchers.IO) {
        val active = db.trackDao().allActive()
        val missing = active.filter { !paths.resolve(it.audioFile).exists() && !it.id.startsWith("seed") }
        val known = mutableSetOf<String>()
        active.forEach { t ->
            known += File(t.audioFile).name
            known += "${t.id}.jpg"; known += "${t.id}_s.jpg"; known += "${t.id}.lrc"; known += "${t.id}.txt"
        }
        val orphans = listOf("audio", "covers", "lyrics").flatMap { folder ->
            File(paths.root, folder).listFiles()?.filter { it.isFile && it.name !in known }.orEmpty()
        }
        CheckResult(missing, orphans)
    }

    // missing songs are removed from the library (their stats stay), orphan files are deleted
    suspend fun fix(result: CheckResult) = withContext(Dispatchers.IO) {
        tracks.delete(result.missing.map { it.id })
        result.orphans.forEach { it.delete() }
    }

    // songs saved with gain 0 were capped by the old "never louder" rule; measure them again
    suspend fun reanalyseQuietSongs() = withContext(Dispatchers.IO) {
        db.trackDao().withZeroGain().filter { !it.id.startsWith("seed") }.forEach { track ->
            val file = paths.resolve(track.audioFile)
            if (file.exists()) runCatching { analyseAudio(file) }.onSuccess { db.trackDao().setGain(track.id, it.gainDb) }
        }
    }

    // measures energy (and a missing tempo) once for every song saved before this existed; a
    // tempo looked up online is used before the measured one
    suspend fun analyseSongs() = withContext(Dispatchers.IO) {
        val songs = db.trackDao().withoutEnergy().filter { !it.id.startsWith("seed") }
        if (songs.isEmpty()) return@withContext
        val started = System.currentTimeMillis()
        var done = 0
        songs.forEach { track ->
            val file = paths.resolve(track.audioFile)
            if (!file.exists()) return@forEach
            val sound = runCatching { analyseAudio(file).sound }.getOrNull() ?: return@forEach
            val bpm = KNOWN_TEMPOS[track.id] ?: sound.bpm
            db.trackDao().setSound(track.id, sound.energy, bpm)
            done++
            Log.d("Lumen", "sound: ${track.title} energy %.2f bpm %.0f (had %s, pulse %.2f)".format(sound.energy, bpm ?: 0f, track.bpm, sound.pulse))
        }
        Log.i("Lumen", "sound: $done of ${songs.size} songs in ${System.currentTimeMillis() - started} ms")
    }

    // songs added from a YouTube link without a Deezer match got a name-only artist ("nm…");
    // when a Deezer artist has the same name, its songs and albums move there and the copy goes
    suspend fun mergeDuplicateArtists() = withContext(Dispatchers.IO) {
        val artists = db.artistDao().all()
        val deezer = artists.filter { it.deezerId != null }.associateBy { normalize(it.name) }
        val pairs = artists.filter { it.id.startsWith("nm") }.mapNotNull { copy -> deezer[normalize(copy.name)]?.let { copy.id to it.id } }
        if (pairs.isEmpty()) return@withContext
        db.withTransaction {
            pairs.forEach { (from, to) ->
                db.trackArtistDao().moveArtist(from, to)
                db.trackArtistDao().deleteForArtist(from)
                db.albumDao().moveArtist(from, to)
                db.artistDao().delete(from)
            }
        }
    }

    private companion object {
        // tempos found on songbpm.com for songs Deezer has none for (one clear value only)
        val KNOWN_TEMPOS = mapOf(
            "6sozknkzpnhe" to 180f, "0pe05us1tohz" to 170f, "3j3scbhbwflz" to 84f, "qrm84y2n3zyr" to 83f,
            "id1ks9wt1gao" to 139f, "g8sf8m9rumbj" to 139f, "my9kf4dg4i4f" to 77f, "d7dmjswkus9s" to 146f,
            "hp5gjan186yu" to 118f, "l0797k70n8hb" to 193.5f, "08rd0hubnqnx" to 125.5f, "rrxyi1tk6s1j" to 108f,
            "xb8c08092lar" to 177f, "lbv0nr444qlb" to 117f, "eyu1a1yjj0l1" to 68f, "c49z2kb6yki4" to 166f,
            "jroukm7tqs0m" to 81.5f, "96a5zh52iq8k" to 109f, "25po9k2cit9a" to 108f, "qeb4qi4ywyj2" to 82.5f,
            "f9vjj2nwiiio" to 87f, "wkict9jxg1hy" to 88f,
        )
    }

    suspend fun resetStatistics() = withContext(Dispatchers.IO) { db.withTransaction { db.playEventDao().deleteAll() } }

    suspend fun setHidden(hidden: Boolean) = withContext(Dispatchers.IO) {
        if (hidden) paths.nomedia.createNewFile() else paths.nomedia.delete()
        val audio = File(paths.root, "audio").listFiles()?.map { it.absolutePath }?.toTypedArray().orEmpty()
        if (audio.isNotEmpty()) MediaScannerConnection.scanFile(context, audio, null, null)
    }

    // copies a backup over the live database and restarts the app so Room opens the restored file
    suspend fun restore(source: File) {
        val temp = File(context.cacheDir, "restore.db")
        withContext(Dispatchers.IO) { source.copyTo(temp, overwrite = true) }
        db.close()
        withContext(Dispatchers.IO) { SnapshotManager.restoreInto(context, temp) }
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)!!
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        context.startActivity(launch)
        Runtime.getRuntime().exit(0)
    }

    suspend fun exportLogs(): File = withContext(Dispatchers.IO) {
        paths.exportsDir.mkdirs()
        val name = "lumen-log-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".txt"
        val file = File(paths.exportsDir, name)
        val process = ProcessBuilder("logcat", "-d", "-v", "time", "--pid=${android.os.Process.myPid()}").redirectErrorStream(true).start()
        file.outputStream().use { out -> process.inputStream.copyTo(out) }
        file
    }
}
