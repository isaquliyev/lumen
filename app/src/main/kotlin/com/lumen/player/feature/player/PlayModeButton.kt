package com.lumen.player.feature.player

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lumen.player.core.db.PlayContext
import com.lumen.player.core.design.PillButton
import com.lumen.player.core.design.PillStyle
import com.lumen.player.feature.shell.LocalPlayer
import com.lumen.player.playback.PlayMode

// cycles Ordered -> Shuffled -> Smart for the whole app; a queue playing from this list follows it
@Composable
fun PlayModeButton(context: PlayContext, contextId: String?, modifier: Modifier = Modifier, activeStyle: PillStyle = PillStyle.EMBER) {
    val player = LocalPlayer.current
    val mode by player.playMode.collectAsStateWithLifecycle()
    val next = PlayMode.entries[(mode.ordinal + 1) % PlayMode.entries.size]
    PillButton(
        when (mode) {
            PlayMode.ORDERED -> "Ordered"
            PlayMode.SHUFFLED -> "Shuffled"
            PlayMode.SMART -> "Smart"
        },
        { player.setPlayMode(next, context, contextId) },
        style = if (mode == PlayMode.ORDERED) PillStyle.OUTLINED else activeStyle,
        icon = when (mode) {
            PlayMode.ORDERED -> Icons.AutoMirrored.Rounded.Sort
            PlayMode.SHUFFLED -> Icons.Rounded.Shuffle
            PlayMode.SMART -> Icons.Rounded.AutoAwesome
        },
        modifier = modifier.testTag("play_mode"),
    )
}
