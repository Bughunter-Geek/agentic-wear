package io.github.sirbughunter.agenticwear.ui

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.wear.compose.foundation.SwipeToDismissBoxState
import androidx.wear.compose.foundation.SwipeToDismissValue
import androidx.wear.compose.foundation.rememberSwipeToDismissBoxState
import androidx.wear.compose.material3.SwipeToDismissBox

/** A destination owns its dismissed state until it leaves composition.
 * The callback overload resets to Default before notifying us, exposing the old
 * screen for a frame. Only a rejected dismissal resets; accepted outgoing screens remain dismissed. */
@Composable
internal fun AwSwipeScreen(
    onDismissed: () -> Boolean,
    userSwipeEnabled: Boolean,
    state: SwipeToDismissBoxState = rememberSwipeToDismissBoxState(),
    content: @Composable BoxScope.(Boolean) -> Unit,
) {
    val dismiss by rememberUpdatedState(onDismissed)
    LaunchedEffect(state.currentValue) {
        if (state.currentValue == SwipeToDismissValue.Dismissed && !dismiss()) {
            state.snapTo(SwipeToDismissValue.Default)
        }
    }
    SwipeToDismissBox(state = state, userSwipeEnabled = userSwipeEnabled, content = content)
}
