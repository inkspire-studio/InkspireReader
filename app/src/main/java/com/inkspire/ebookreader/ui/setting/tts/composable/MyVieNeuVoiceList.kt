package com.inkspire.ebookreader.ui.setting.tts.composable

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.inkspire.ebookreader.R
import com.inkspire.ebookreader.tts.vieneu.turbo.VieNeuTurboVoice
import com.inkspire.ebookreader.ui.bookcontent.styling.StylingState

/**
 * VieNeu's preset voices, each with its author's description (gender, accent and reading style, in Vietnamese), with the
 * voice called [selectedVoice] marked.
 */
@Composable
fun MyVieNeuVoiceList(
    voices: List<VieNeuTurboVoice>,
    selectedVoice: String,
    stylingState: StylingState?,
    onVoiceClick: (VieNeuTurboVoice) -> Unit,
) {
    val textColor = stylingState?.stylePreferences?.textColor ?: MaterialTheme.colorScheme.onSurfaceVariant
    val fontFamily = stylingState?.fontFamilies?.get(stylingState.stylePreferences.fontFamily)
    LazyColumn(
        modifier = Modifier
            .padding(vertical = 4.dp)
            .fillMaxWidth()
    ) {
        items(voices, key = { it.name }) { voice ->
            val isSelected = voice.name == selectedVoice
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
                        onClick = { onVoiceClick(voice) }
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .weight(1f)
                ) {
                    Text(text = voice.name, color = textColor, fontFamily = fontFamily)
                    Text(
                        text = voice.description,
                        color = textColor.copy(alpha = 0.7f),
                        fontFamily = fontFamily,
                        style = MaterialTheme.typography.labelMedium,
                    )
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
    }
}
