package cythen.hyperdrop.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TabRowWithContour
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Horizontal gain selector rendered with the same contour tab row used by the ANC
 * strength picker, so the gain control looks and behaves like the noise-cancellation
 * secondary menu instead of a dropdown.
 */
@Composable
fun GainTabRow(
    labels: List<String>,
    selectedIndex: Int,
    onSelected: (Int) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val height = 45.dp
    val itemSpacing = 9.dp
    val outerPadding = 12.dp
    val tabMaxWidth = 98.dp
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        val rowModifier = Modifier
            .padding(horizontal = outerPadding)
            .fillMaxWidth(if (maxWidth >= 480.dp) 0.8f else 1f)

        TabRowWithContour(
            tabs = labels.map { "" },
            selectedTabIndex = selectedIndex,
            onTabSelected = { index -> if (enabled) onSelected(index) },
            modifier = rowModifier,
            minWidth = 0.dp,
            maxWidth = tabMaxWidth,
            height = height,
            itemSpacing = itemSpacing,
        )

        Row(
            modifier = rowModifier.height(height),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            labels.forEachIndexed { index, label ->
                val isSelected = index == selectedIndex
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(height),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        fontSize = 14.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (isSelected) {
                            MiuixTheme.colorScheme.primary
                        } else {
                            MiuixTheme.colorScheme.onBackground
                        },
                    )
                }
                if (index != labels.lastIndex) {
                    Spacer(modifier = Modifier.size(itemSpacing))
                }
            }
        }
    }
}
