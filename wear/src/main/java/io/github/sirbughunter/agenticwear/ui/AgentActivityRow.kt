package io.github.sirbughunter.agenticwear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.model.AgentActivity
import io.github.sirbughunter.agenticwear.model.AgentActivityStatus

@Composable
internal fun AgentActivityRow(agent: AgentActivity, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(bottom = 8.dp)
        .clip(RoundedCornerShape(16.dp)).background(Aw.Surface)
        .padding(horizontal = 10.dp, vertical = 8.dp)
        .semantics { stateDescription = "${agent.name}: ${agent.status.label}"; liveRegion = LiveRegionMode.Polite }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            StatusIndicator(when (agent.status) {
                AgentActivityStatus.RUNNING -> StatusKind.Working
                AgentActivityStatus.COMPLETED -> StatusKind.Ready
                AgentActivityStatus.FAILED -> StatusKind.Error
                else -> StatusKind.Attention
            })
            Text(agent.name, style = AwType.Caption.copy(color = Aw.Text), maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).maskCaptureContent())
        }
        if (agent.task != "Delegated task" && agent.task != agent.name) {
            Text(agent.task, style = AwType.Caption, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp).maskCaptureContent())
        }
        Text(agent.status.label, style = AwType.Micro, modifier = Modifier.padding(top = 3.dp))
    }
}
