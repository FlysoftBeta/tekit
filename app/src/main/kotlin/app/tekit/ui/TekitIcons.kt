package app.tekit.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.twotone.ArrowBack
import androidx.compose.material.icons.automirrored.twotone.FactCheck
import androidx.compose.material.icons.automirrored.twotone.InsertDriveFile
import androidx.compose.material.icons.automirrored.twotone.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.twotone.Label
import androidx.compose.material.icons.automirrored.twotone.NoteAdd
import androidx.compose.material.icons.automirrored.twotone.OpenInNew
import androidx.compose.material.icons.automirrored.twotone.ReceiptLong
import androidx.compose.material.icons.twotone.Add
import androidx.compose.material.icons.twotone.AdminPanelSettings
import androidx.compose.material.icons.twotone.Android
import androidx.compose.material.icons.twotone.ArrowUpward
import androidx.compose.material.icons.twotone.AspectRatio
import androidx.compose.material.icons.twotone.BarChart
import androidx.compose.material.icons.twotone.Block
import androidx.compose.material.icons.twotone.Bluetooth
import androidx.compose.material.icons.twotone.Bolt
import androidx.compose.material.icons.twotone.Build
import androidx.compose.material.icons.twotone.Check
import androidx.compose.material.icons.twotone.Close
import androidx.compose.material.icons.twotone.CallMerge
import androidx.compose.material.icons.twotone.ContentCut
import androidx.compose.material.icons.twotone.CreateNewFolder
import androidx.compose.material.icons.twotone.Dashboard
import androidx.compose.material.icons.twotone.DateRange
import androidx.compose.material.icons.twotone.Delete
import androidx.compose.material.icons.twotone.Description
import androidx.compose.material.icons.twotone.Dns
import androidx.compose.material.icons.twotone.DragIndicator
import androidx.compose.material.icons.twotone.Edit
import androidx.compose.material.icons.twotone.FilterAlt
import androidx.compose.material.icons.twotone.Folder
import androidx.compose.material.icons.twotone.GridView
import androidx.compose.material.icons.twotone.HomeRepairService
import androidx.compose.material.icons.twotone.Info
import androidx.compose.material.icons.twotone.KeyboardArrowDown
import androidx.compose.material.icons.twotone.Lock
import androidx.compose.material.icons.twotone.Memory
import androidx.compose.material.icons.twotone.MyLocation
import androidx.compose.material.icons.twotone.PlayArrow
import androidx.compose.material.icons.twotone.PowerSettingsNew
import androidx.compose.material.icons.twotone.Public
import androidx.compose.material.icons.twotone.Refresh
import androidx.compose.material.icons.twotone.Remove
import androidx.compose.material.icons.twotone.RocketLaunch
import androidx.compose.material.icons.twotone.Save
import androidx.compose.material.icons.twotone.ScreenSearchDesktop
import androidx.compose.material.icons.twotone.Search
import androidx.compose.material.icons.twotone.SettingsAccessibility
import androidx.compose.material.icons.twotone.Speed
import androidx.compose.material.icons.twotone.Stop
import androidx.compose.material.icons.twotone.SystemUpdate
import androidx.compose.material.icons.twotone.TabletAndroid
import androidx.compose.material.icons.twotone.PictureInPictureAlt
import androidx.compose.material.icons.twotone.OpenInFull
import androidx.compose.material.icons.twotone.Terminal
import androidx.compose.material.icons.twotone.Timer
import androidx.compose.material.icons.twotone.Tune
import androidx.compose.material.icons.twotone.Usb
import androidx.compose.material.icons.twotone.VerifiedUser
import androidx.compose.material.icons.twotone.VisibilityOff
import androidx.compose.material.icons.twotone.VpnLock
import androidx.compose.material.icons.twotone.Warning
import androidx.compose.material.icons.twotone.WebAssetOff
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * The App's icons by role, all from the Material TwoTone set.
 *
 * Screens take icons only from here, so one role has one glyph everywhere and the styles never mix.
 */
internal object TekitIcons {
    // Destinations
    val Overview: ImageVector get() = Icons.TwoTone.Speed
    val Apps: ImageVector get() = Icons.TwoTone.GridView
    val Wellbeing: ImageVector get() = Icons.TwoTone.BarChart
    val Network: ImageVector get() = Icons.TwoTone.Public
    val Device: ImageVector get() = Icons.TwoTone.TabletAndroid
    val Maintenance: ImageVector get() = Icons.TwoTone.HomeRepairService

    // Status
    val ShieldCheck: ImageVector get() = Icons.TwoTone.VerifiedUser
    val Warning: ImageVector get() = Icons.TwoTone.Warning
    val Daemon: ImageVector get() = Icons.TwoTone.Dns
    val Vpn: ImageVector get() = Icons.TwoTone.VpnLock
    val Accessibility: ImageVector get() = Icons.TwoTone.SettingsAccessibility
    val Lock: ImageVector get() = Icons.TwoTone.Lock
    val Bolt: ImageVector get() = Icons.TwoTone.Bolt
    val Terminal: ImageVector get() = Icons.TwoTone.Terminal
    val Info: ImageVector get() = Icons.TwoTone.Info
    val Power: ImageVector get() = Icons.TwoTone.PowerSettingsNew
    val Repair: ImageVector get() = Icons.TwoTone.Build

    // Network
    val Panel: ImageVector get() = Icons.TwoTone.Dashboard
    val Kernel: ImageVector get() = Icons.TwoTone.Memory
    val ProcessLookup: ImageVector get() = Icons.TwoTone.ScreenSearchDesktop
    val BlockTelemetry: ImageVector get() = Icons.TwoTone.VisibilityOff
    val Policy: ImageVector get() = Icons.AutoMirrored.TwoTone.FactCheck
    val BlockDialog: ImageVector get() = Icons.TwoTone.WebAssetOff

    // Device
    val Density: ImageVector get() = Icons.TwoTone.AspectRatio
    val Usb: ImageVector get() = Icons.TwoTone.Usb
    val Bluetooth: ImageVector get() = Icons.TwoTone.Bluetooth
    val Admin: ImageVector get() = Icons.TwoTone.AdminPanelSettings

    // Logs and maintenance
    val Logs: ImageVector get() = Icons.AutoMirrored.TwoTone.ReceiptLong
    val Sliders: ImageVector get() = Icons.TwoTone.Tune
    val Keyword: ImageVector get() = Icons.AutoMirrored.TwoTone.Label
    val Search: ImageVector get() = Icons.TwoTone.Search
    val Filter: ImageVector get() = Icons.TwoTone.FilterAlt
    val Locate: ImageVector get() = Icons.TwoTone.MyLocation
    val Timer: ImageVector get() = Icons.TwoTone.Timer
    val History: ImageVector get() = Icons.TwoTone.DateRange
    val Update: ImageVector get() = Icons.TwoTone.SystemUpdate
    val Delete: ImageVector get() = Icons.TwoTone.Delete
    val Block: ImageVector get() = Icons.TwoTone.Block

    // Files
    val File: ImageVector get() = Icons.AutoMirrored.TwoTone.InsertDriveFile
    val Document: ImageVector get() = Icons.TwoTone.Description
    val FileAdd: ImageVector get() = Icons.AutoMirrored.TwoTone.NoteAdd
    val Folder: ImageVector get() = Icons.TwoTone.Folder
    val FolderAdd: ImageVector get() = Icons.TwoTone.CreateNewFolder
    val Save: ImageVector get() = Icons.TwoTone.Save
    val Edit: ImageVector get() = Icons.TwoTone.Edit
    val Cut: ImageVector get() = Icons.TwoTone.ContentCut
    val Merge: ImageVector get() = Icons.TwoTone.CallMerge
    val Package: ImageVector get() = Icons.TwoTone.Android

    // Actions
    val Play: ImageVector get() = Icons.TwoTone.PlayArrow
    val Stop: ImageVector get() = Icons.TwoTone.Stop
    val OpenExternal: ImageVector get() = Icons.AutoMirrored.TwoTone.OpenInNew
    val Refresh: ImageVector get() = Icons.TwoTone.Refresh
    val Add: ImageVector get() = Icons.TwoTone.Add
    val Remove: ImageVector get() = Icons.TwoTone.Remove
    val Check: ImageVector get() = Icons.TwoTone.Check
    val Close: ImageVector get() = Icons.TwoTone.Close
    val Back: ImageVector get() = Icons.AutoMirrored.TwoTone.ArrowBack
    val Up: ImageVector get() = Icons.TwoTone.ArrowUpward
    val ChevronRight: ImageVector get() = Icons.AutoMirrored.TwoTone.KeyboardArrowRight
    val ChevronDown: ImageVector get() = Icons.TwoTone.KeyboardArrowDown
    val Drag: ImageVector get() = Icons.TwoTone.DragIndicator
    val CloseAllTasks: ImageVector get() = Icons.TwoTone.RocketLaunch
    val Floating: ImageVector get() = Icons.TwoTone.PictureInPictureAlt
    val MaximizeWindow: ImageVector get() = Icons.TwoTone.OpenInFull
}
