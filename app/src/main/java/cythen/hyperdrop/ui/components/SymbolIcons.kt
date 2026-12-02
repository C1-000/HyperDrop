package cythen.hyperdrop.ui.components

import androidx.compose.ui.graphics.vector.ImageVector
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Edit
import top.yukonga.miuix.kmp.icon.symbol.Months
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.symbol.toImageVector

/**
 * Bridges the miuix-icons-symbol (VariableSymbol) icons to the ImageVector
 * type used by the existing Miuix basic Icon / NavigationBarItem call sites.
 */
internal object SymbolIcons {
    val Settings: ImageVector get() = MiuixIcons.Symbol.Settings.toImageVector()
    val Back: ImageVector get() = MiuixIcons.Symbol.Back.toImageVector()
    val Delete: ImageVector get() = MiuixIcons.Symbol.Delete.toImageVector()
    val Close: ImageVector get() = MiuixIcons.Symbol.Close1.toImageVector()
    val Add: ImageVector get() = MiuixIcons.Symbol.Add.toImageVector()
    val Edit: ImageVector get() = MiuixIcons.Symbol.Edit.toImageVector()
    val Months: ImageVector get() = MiuixIcons.Symbol.Months.toImageVector()
    val Refresh: ImageVector get() = MiuixIcons.Symbol.Refresh.toImageVector()
}
