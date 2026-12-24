package app.universal.patch.manager.ui.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.universal.patch.manager.R

/** Floating actions that slide behind a handle at the trailing edge of the screen. */
@Composable
internal fun CollapsibleFloatingActions(
    collapsed: Boolean,
    onToggle: () -> Unit,
    actions: @Composable RowScope.() -> Unit
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val slideDirection = if (isRtl) -1 else 1
    val slideSpec = tween<IntOffset>(durationMillis = 220, easing = FastOutSlowInEasing)
    val sizeSpec = tween<IntSize>(durationMillis = 220, easing = FastOutSlowInEasing)
    Row(
        modifier = Modifier.heightIn(min = 56.dp).offset(x = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AnimatedVisibility(
            visible = !collapsed,
            enter = fadeIn(animationSpec = tween(180)) +
                expandHorizontally(expandFrom = Alignment.End, animationSpec = sizeSpec) +
                slideInHorizontally(initialOffsetX = { slideDirection * it / 2 }, animationSpec = slideSpec),
            exit = fadeOut(animationSpec = tween(180)) +
                shrinkHorizontally(shrinkTowards = Alignment.End, animationSpec = sizeSpec) +
                slideOutHorizontally(targetOffsetX = { slideDirection * it / 2 }, animationSpec = slideSpec)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = actions
            )
        }
        Box(
            modifier = Modifier
                .size(width = 22.dp, height = 56.dp)
                .clip(RoundedCornerShape(topStart = 22.dp, bottomStart = 22.dp))
                .background(MaterialTheme.colorScheme.primaryContainer)
                .clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onToggle),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (collapsed != isRtl) Icons.Outlined.ChevronLeft else Icons.Outlined.ChevronRight,
                contentDescription = stringResource(
                    if (collapsed) R.string.patch_selection_toggle_expand else R.string.patch_selection_toggle_collapse
                ),
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}
