package com.inkspire.ebookreader.ui.setting.tts.composable

import android.speech.tts.TextToSpeech
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.inkspire.ebookreader.R
import com.inkspire.ebookreader.tts.vieneu.VieNeuModel
import com.inkspire.ebookreader.ui.bookcontent.styling.StylingState

/**
 * The speech engine row of the TTS settings: the engine in use, opening the engine list on tap. Drawn like the language and
 * voice rows beside it, in the reader's colors when [stylingState] is given and the app theme otherwise.
 */
@Composable
fun MyTTSEngineSummary(
    engineLabel: String,
    stylingState: StylingState?,
    onClick: () -> Unit,
) {
    val textColor = stylingState?.stylePreferences?.textColor ?: MaterialTheme.colorScheme.onSurfaceVariant
    val fontFamily = stylingState?.fontFamilies?.get(stylingState.stylePreferences.fontFamily)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 4.dp)
            .border(
                width = 1.dp,
                color = stylingState?.stylePreferences?.textColor ?: MaterialTheme.colorScheme.outlineVariant,
                shape = RoundedCornerShape(8.dp)
            )
            .clip(shape = RoundedCornerShape(8.dp)),
    ) {
        Row(
            modifier = Modifier
                .background(color = stylingState?.containerColor ?: MaterialTheme.colorScheme.surfaceVariant)
                .padding(8.dp)
                .fillMaxWidth()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = onClick,
                ),
        ) {
            Icon(
                painter = painterResource(id = R.drawable.ic_headphones),
                contentDescription = null,
                tint = textColor
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.tts_engine),
                color = textColor,
                fontFamily = fontFamily,
            )
            Spacer(modifier = Modifier.weight(1f))
            Icon(
                painter = painterResource(id = R.drawable.ic_arrow_right),
                contentDescription = null,
                tint = textColor
            )
        }
        Text(
            text = engineLabel,
            modifier = Modifier.padding(8.dp),
            color = textColor,
            fontFamily = fontFamily,
        )
    }
}

/**
 * The speech engines installed on the device, as Android lists them, with [selectedEngine] (a package name) marked, and
 * [vieNeu] below them when the phone can run it. Picking one only reports it: the caller stores it, and the engine is started
 * from the stored preference.
 */
@Composable
fun MyTTSEngineList(
    engines: List<TextToSpeech.EngineInfo>,
    selectedEngine: String,
    stylingState: StylingState?,
    onEngineClick: (TextToSpeech.EngineInfo) -> Unit,
    vieNeu: (@Composable () -> Unit)? = null,
) {
    val textColor = stylingState?.stylePreferences?.textColor ?: MaterialTheme.colorScheme.onSurfaceVariant
    LazyColumn(modifier = Modifier.fillMaxWidth()) {
        items(engines, key = { it.name }) { engine ->
            val isSelected = engine.name == selectedEngine
            Row(
                modifier = Modifier
                    .then(
                        if (isSelected) {
                            Modifier.background(
                                color = stylingState?.textBackgroundColor ?: MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(16.dp)
                            )
                        } else {
                            Modifier
                        }
                    )
                    .fillMaxWidth()
                    .padding(4.dp)
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = { onEngineClick(engine) }
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = engine.label,
                    modifier = Modifier
                        .padding(4.dp)
                        .weight(1f),
                    color = textColor,
                    fontFamily = stylingState?.fontFamilies?.get(stylingState.stylePreferences.fontFamily),
                )
                if (isSelected) {
                    Icon(
                        modifier = Modifier.padding(end = 4.dp),
                        painter = painterResource(id = R.drawable.ic_confirm),
                        contentDescription = null,
                        tint = textColor
                    )
                }
            }
        }
        if (vieNeu != null) item(key = "vieneu") { vieNeu() }
    }
}

/**
 * VieNeu in the engine list: the Vietnamese voice that runs on the phone. Until its files are downloaded, tapping starts the
 * download and the row shows its progress; once they are, tapping chooses it.
 */
@Composable
fun MyVieNeuEngineRow(
    isSelected: Boolean,
    isInstalled: Boolean,
    downloadProgress: Float?,
    downloadFailed: Boolean,
    stylingState: StylingState?,
    onClick: () -> Unit,
) {
    val textColor = stylingState?.stylePreferences?.textColor ?: MaterialTheme.colorScheme.onSurfaceVariant
    val fontFamily = stylingState?.fontFamilies?.get(stylingState.stylePreferences.fontFamily)
    Row(
        modifier = Modifier
            .then(
                if (isSelected) {
                    Modifier.background(
                        color = stylingState?.textBackgroundColor ?: MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(16.dp)
                    )
                } else {
                    Modifier
                }
            )
            .fillMaxWidth()
            .padding(4.dp)
            .clickable(
                enabled = downloadProgress == null,
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onClick
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .padding(4.dp)
                .weight(1f)
        ) {
            Text(text = stringResource(R.string.tts_engine_vieneu), color = textColor, fontFamily = fontFamily)
            Text(
                text = when {
                    downloadProgress != null ->
                        stringResource(R.string.tts_vieneu_downloading_fmt, (downloadProgress * 100).toInt())
                    isInstalled -> stringResource(R.string.tts_vieneu_ready)
                    downloadFailed -> stringResource(R.string.tts_vieneu_download_failed)
                    else -> stringResource(R.string.tts_vieneu_download_fmt, (VieNeuModel.totalBytes / 1_000_000).toInt())
                },
                color = textColor.copy(alpha = 0.7f),
                fontFamily = fontFamily,
                style = MaterialTheme.typography.labelMedium,
            )
            if (downloadProgress != null) {
                LinearProgressIndicator(
                    progress = { downloadProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    color = textColor,
                    trackColor = textColor.copy(alpha = 0.2f),
                )
            }
        }
        if (isSelected) {
            Icon(
                modifier = Modifier.padding(end = 4.dp),
                painter = painterResource(id = R.drawable.ic_confirm),
                contentDescription = null,
                tint = textColor
            )
        }
    }
}
