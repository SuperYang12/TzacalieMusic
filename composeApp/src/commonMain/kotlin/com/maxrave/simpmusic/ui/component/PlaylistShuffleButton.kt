package com.maxrave.simpmusic.ui.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.maxrave.simpmusic.ui.icon.Shuffle
import com.maxrave.simpmusic.ui.icon.SimpIcons
import org.jetbrains.compose.resources.stringResource
import simpmusic.composeapp.generated.resources.Res
import simpmusic.composeapp.generated.resources.shuffle
import simpmusic.composeapp.generated.resources.shuffle_without_repeats

@Composable
internal fun PlaylistShuffleButton(
    modifier: Modifier,
    tint: Color,
    onShuffle: () -> Unit,
    onShuffleWithoutRepeats: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Box(
            modifier = modifier.clickable(role = Role.Button) { expanded = true },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = SimpIcons.Shuffle,
                contentDescription = stringResource(Res.string.shuffle),
                tint = tint,
                modifier = Modifier.size(22.dp),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.shuffle)) },
                onClick = {
                    expanded = false
                    onShuffle()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.shuffle_without_repeats)) },
                onClick = {
                    expanded = false
                    onShuffleWithoutRepeats()
                },
            )
        }
    }
}
