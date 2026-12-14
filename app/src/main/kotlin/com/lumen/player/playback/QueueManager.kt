package com.lumen.player.playback

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.lumen.player.core.db.PlayContext
import com.lumen.player.core.db.TrackRow
import com.lumen.player.core.net.LumenJson
import com.lumen.player.core.storage.LumenPaths
import com.lumen.player.data.TrackRepository
import com.lumen.player.playback.smart.SmartQueue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

// gives the service's ExoPlayer to in-process code; set by PlaybackService
@Singleton
class PlayerHolder @Inject constructor() {
    val player = MutableStateFlow<ExoPlayer?>(null)
    // Next on the session's own player (Smart picks the song first); set by PlaybackService
    var skipNext: (() -> Unit)? = null
    suspend fun await(): ExoPlayer = player.filterNotNull().first()
}

// the queue: our own shuffle and Smart order (ExoPlayer always plays in order), play next, add to queue, persistence.
// every method must be called on the main thread, like the player itself
@Singleton
class QueueManager @Inject constructor(
    private val holder: PlayerHolder,
    private val contextHolder: PlaybackContextHolder,
    private val tracks: TrackRepository,
    private val paths: LumenPaths,
    private val store: DataStore<Preferences>,
    private val smart: SmartQueue,
    private val picked: PickedHolder,
) {
    private val key = stringPreferencesKey("saved_queue")
    private val repeatAllMigrated = booleanPreferencesKey("repeat_all_default")
    private var originalOrder: List<String> = emptyList()
    // the list's songs as media items, so Smart can put them in a new order at any time
    private val items = HashMap<String, MediaItem>()
    private val _mode = MutableStateFlow(PlayMode.ORDERED)
    val mode: StateFlow<PlayMode> = _mode.asStateFlow()

    var connectRequest: (() -> Unit)? = null

    private suspend fun player(): ExoPlayer {
        if (holder.player.value == null) connectRequest?.invoke()
        return holder.await()
    }

    private companion object {
        const val SMART_HISTORY = 50
        const val SMART_HISTORY_MAX = 200
    }

    // a tapped song (startIndex in rows) is the user's pick; -1 means "Play" (random or Smart first song)
    suspend fun play(rows: List<TrackRow>, startIndex: Int, context: PlayContext, contextId: String?, contextName: String, mode: PlayMode = PlayMode.ORDERED) {
        if (rows.isEmpty()) return
        val player = player()
        originalOrder = rows.map { it.id }
        _mode.value = mode
        contextHolder.set(context, contextId, contextName)
        if (startIndex in rows.indices) picked.mark(rows[startIndex].id)
        if (mode == PlayMode.SMART) {
            remember(rows)
            val ids = originalOrder.distinct()
            val first = if (startIndex in rows.indices) rows[startIndex].id else smart.first(ids) ?: ids.first()
            val tail = smart.order(ids, first, emptyList()) ?: ids.filter { it != first }.shuffled()
            player.setMediaItems((listOf(first) + tail).mapNotNull { items[it] }, 0, 0L)
        } else {
            val shuffle = mode == PlayMode.SHUFFLED
            val start = if (startIndex in rows.indices) startIndex else if (shuffle) rows.indices.random() else 0
            val ordered = if (shuffle) listOf(rows[start]) + (rows.take(start) + rows.drop(start + 1)).shuffled() else rows
            player.setMediaItems(ordered.map { it.toMediaItem(paths) }, if (shuffle) 0 else start, 0L)
        }
        player.prepare()
        player.play()
    }

    private fun remember(rows: List<TrackRow>) {
        items.clear()
        rows.forEach { items[it.id] = it.toMediaItem(paths) }
    }

    // Smart mode: puts the songs after the current one (and after the user's queued songs) in a
    // new Smart order; called when a song starts. Past 200 songs before the current one, the oldest
    // are removed in one go (down to 50), so the playing position rarely shifts
    suspend fun smartReorder() {
        if (_mode.value != PlayMode.SMART) return
        smart.model()
        smartReorderNow()
    }

    // the same without waiting; used right before Next, so the skip is already counted
    fun smartReorderNow() {
        if (_mode.value != PlayMode.SMART) return
        val player = holder.player.value ?: return
        if (player.mediaItemCount == 0) return
        val currentMediaId = player.currentMediaItem?.mediaId ?: return
        if (isStream(currentMediaId)) return
        val pool = originalOrder.filter { it in items }.distinct()
        if (pool.size < 2) return
        val current = player.currentMediaItemIndex
        val currentId = trackIdOf(currentMediaId).takeIf { it in items }
        val history = (current - 1 downTo maxOf(0, current - 5)).map { trackIdOf(player.getMediaItemAt(it).mediaId) }
        val order = smart.order(pool, currentId, history) ?: return
        val tailStart = current + 1 + userQueuedCount(player)
        player.replaceMediaItems(tailStart, player.mediaItemCount, order.mapNotNull { items[it] })
        if (current > SMART_HISTORY_MAX) player.removeMediaItems(0, current - SMART_HISTORY)
    }

    suspend fun playStream(item: MediaItem, name: String = "Streaming") {
        val player = player()
        originalOrder = emptyList()
        contextHolder.set(PlayContext.QUEUE, null, name)
        player.setMediaItems(listOf(item))
        player.prepare()
        player.play()
    }

    // adds a streamed song to the end of a stream list, only while that list is still the one playing
    fun appendStream(item: MediaItem, firstMediaId: String): Boolean {
        val player = holder.player.value ?: return false
        if (player.mediaItemCount == 0 || player.getMediaItemAt(0).mediaId != firstMediaId) return false
        player.addMediaItem(item)
        return true
    }

    fun userQueuedCount(player: Player): Int {
        var count = 0
        var i = player.currentMediaItemIndex + 1
        while (i < player.mediaItemCount && isUserQueued(player.getMediaItemAt(i).mediaId)) {
            count++
            i++
        }
        return count
    }

    // "Play next" and "Add to queue" both go to the end of the user-queued block, first in first out
    suspend fun enqueue(rows: List<TrackRow>, playNow: Boolean = false) {
        if (rows.isEmpty()) return
        val player = player()
        if (player.mediaItemCount == 0) {
            play(rows, 0, PlayContext.QUEUE, null, "Your queue")
            return
        }
        val at = player.currentMediaItemIndex + 1 + userQueuedCount(player)
        player.addMediaItems(at, rows.map { it.toMediaItem(paths, userQueued = true) })
        if (playNow) player.seekTo(at, 0)
    }

    // the player screen's button: Ordered -> Shuffled -> Smart -> Ordered
    suspend fun cycleMode() = setMode(PlayMode.entries[(_mode.value.ordinal + 1) % PlayMode.entries.size])

    suspend fun setMode(mode: PlayMode) {
        val player = player()
        val old = _mode.value
        _mode.value = mode
        if (player.mediaItemCount == 0 || old == mode) return
        if (mode == PlayMode.SMART) {
            if (originalOrder.any { it !in items }) remember(tracks.rows(originalOrder))
            smartReorder()
            return
        }
        val current = player.currentMediaItemIndex
        val tailStart = current + 1 + userQueuedCount(player)
        if (mode == PlayMode.SHUFFLED) {
            if (tailStart < player.mediaItemCount) {
                val tail = (tailStart until player.mediaItemCount).map { player.getMediaItemAt(it) }.shuffled()
                player.replaceMediaItems(tailStart, player.mediaItemCount, tail)
            }
        } else {
            val currentId = trackIdOf(player.currentMediaItem?.mediaId ?: return)
            val position = originalOrder.indexOf(currentId)
            if (position < 0) return
            val after = tracks.rows(originalOrder.drop(position + 1)).map { it.toMediaItem(paths) }
            val before = tracks.rows(originalOrder.take(position)).map { it.toMediaItem(paths) }
            player.replaceMediaItems(tailStart, player.mediaItemCount, after)
            player.replaceMediaItems(0, current, before)
        }
    }

    // Artist Focus: drops the queue songs that are not in ids (the current song and songs the user
    // queued stay); when no focused song is left, the other focused songs from the library are added
    suspend fun keepOnly(ids: Set<String>, fallback: List<TrackRow>) {
        val player = holder.player.value ?: return
        if (player.mediaItemCount == 0) return
        val current = player.currentMediaItemIndex
        fun keep(item: MediaItem) = isUserQueued(item.mediaId) || trackIdOf(item.mediaId) in ids
        val before = (0 until current).map { player.getMediaItemAt(it) }.filter(::keep)
        val after = (current + 1 until player.mediaItemCount).map { player.getMediaItemAt(it) }.filter(::keep)
        player.replaceMediaItems(current + 1, player.mediaItemCount, after)
        player.replaceMediaItems(0, current, before)
        originalOrder = originalOrder.filter { it in ids }
        if (before.none { !isUserQueued(it.mediaId) } && after.none { !isUserQueued(it.mediaId) }) {
            val currentId = trackIdOf(player.currentMediaItem?.mediaId ?: return)
            val others = fallback.filter { it.id != currentId }.let { if (_mode.value != PlayMode.ORDERED) it.shuffled() else it }
            player.addMediaItems(others.map { it.toMediaItem(paths) })
            originalOrder = listOf(currentId) + others.map { it.id }
            others.forEach { items[it.id] = it.toMediaItem(paths) }
            contextHolder.set(PlayContext.ARTIST, fallback.firstOrNull()?.primaryArtistId, "Focus")
        }
        smartReorder()
    }

    // queues saved before "repeat all" became the default have "off" only because it was the old
    // default, so it is turned into "repeat all" once; after that the saved choice is kept
    suspend fun restoredRepeatMode(saved: Int): Int {
        if (store.data.first()[repeatAllMigrated] == true) return saved
        store.edit { it[repeatAllMigrated] = true }
        return if (saved == Player.REPEAT_MODE_OFF) Player.REPEAT_MODE_ALL else saved
    }

    fun cycleRepeat(player: Player) {
        player.repeatMode = when (player.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    suspend fun clearUserQueue() {
        val player = player()
        val start = player.currentMediaItemIndex + 1
        val count = userQueuedCount(player)
        if (count > 0) player.removeMediaItems(start, start + count)
    }

    // removes the given tracks everywhere in the queue (used after deleting songs)
    suspend fun removeTracks(ids: Set<String>) {
        val player = holder.player.value ?: return
        for (i in player.mediaItemCount - 1 downTo 0) {
            if (trackIdOf(player.getMediaItemAt(i).mediaId) in ids) player.removeMediaItem(i)
        }
        originalOrder = originalOrder.filter { it !in ids }
        ids.forEach { items.remove(it) }
    }

    suspend fun save(player: Player) {
        if (player.mediaItemCount == 0) return
        if ((0 until player.mediaItemCount).all { isStream(player.getMediaItemAt(it).mediaId) }) return
        val saved = SavedQueue(
            mediaIds = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId },
            originalOrder = originalOrder,
            index = player.currentMediaItemIndex,
            positionMs = player.currentPosition,
            shuffle = _mode.value != PlayMode.ORDERED,
            repeatMode = player.repeatMode,
            contextType = contextHolder.current.type.name,
            contextId = contextHolder.current.id,
            contextName = contextHolder.current.name,
            mode = _mode.value.name,
        )
        store.edit { it[key] = LumenJson.encodeToString(SavedQueue.serializer(), saved) }
    }

    suspend fun loadSaved(): SavedQueue? =
        store.data.first()[key]?.let { runCatching { LumenJson.decodeFromString(SavedQueue.serializer(), it) }.getOrNull() }

    // builds the saved queue's media items (deleted songs are dropped) and restores the queue state
    suspend fun restoreItems(): Pair<List<MediaItem>, SavedQueue>? {
        val saved = loadSaved() ?: return null
        val rows = tracks.rows(saved.mediaIds.map(::trackIdOf).distinct()).filter { it.deletedAt == null }.associateBy { it.id }
        val items = saved.mediaIds.mapNotNull { mediaId -> rows[trackIdOf(mediaId)]?.toMediaItem(paths, isUserQueued(mediaId)) }
        if (items.isEmpty()) return null
        _mode.value = saved.playMode
        if (saved.playMode == PlayMode.SMART) {
            // Smart may have dropped old songs of the list from the queue, so the whole list is loaded
            remember(tracks.rows(saved.originalOrder.distinct()).filter { it.deletedAt == null })
            originalOrder = saved.originalOrder.filter { it in this.items }
        } else {
            originalOrder = saved.originalOrder.filter { it in rows }
        }
        contextHolder.set(runCatching { PlayContext.valueOf(saved.contextType) }.getOrDefault(PlayContext.QUEUE), saved.contextId, saved.contextName)
        return items to saved.copy(index = saved.index.coerceIn(0, items.lastIndex))
    }
}
