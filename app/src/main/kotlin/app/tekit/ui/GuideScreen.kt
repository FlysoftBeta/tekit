package app.tekit.ui

import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.annotation.RawRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import app.tekit.R

@Composable
internal fun GuideScreen() {
    val uriHandler = LocalUriHandler.current
    var releaseLinkUnavailable by rememberSaveable { mutableStateOf(false) }
    var video by rememberSaveable { mutableStateOf<GuideVideo?>(null) }
    PageContent {
        SettingsSection(stringResource(R.string.guide_release_notes)) {
            SectionRow {
                Text(
                    stringResource(R.string.guide_v4_highlight),
                    style = MaterialTheme.typography.titleLarge,
                )
                GuideText(R.string.guide_v4_summary)
            }
        }
        SettingsSection(stringResource(R.string.guide_essentials)) {
            GuideTopic(R.string.guide_pause) {
                GuideText(R.string.guide_pause_steps)
            }
            GuideTopic(R.string.guide_recovery) {
                GuideVideoButton(GuideVideo.Recovery) { video = GuideVideo.Recovery }
                GuideText(R.string.guide_recovery_path)
                Image(
                    painter = painterResource(R.drawable.guide_companion_shortcut),
                    contentDescription = stringResource(R.string.guide_recovery_image),
                    modifier = Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium),
                )
                GuideText(R.string.guide_resume_steps)
                GuideText(R.string.guide_activation_steps)
            }
            GuideTopic(R.string.maintenance_update) {
                GuideText(R.string.guide_update_steps)
                GuideVideoButton(GuideVideo.Update) { video = GuideVideo.Update }
                TextButton(onClick = {
                    releaseLinkUnavailable = runCatching {
                        uriHandler.openUri(RELEASES_URL)
                    }.isFailure
                }) {
                    ButtonIcon(TekitIcons.OpenExternal)
                    Text(stringResource(R.string.guide_open_releases))
                }
                if (releaseLinkUnavailable) {
                    GuideText(R.string.guide_open_releases_error)
                    SelectionContainer {
                        Text(RELEASES_URL, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        SettingsSection(stringResource(R.string.guide_features)) {
            GuideTopic(R.string.guide_dock) {
                GuideText(R.string.guide_dock_steps)
                GuideVideoButton(GuideVideo.Dock) { video = GuideVideo.Dock }
            }
            GuideTopic(R.string.action_install_package) {
                GuideText(R.string.guide_install_steps)
                GuideVideoButton(GuideVideo.Install) { video = GuideVideo.Install }
            }
            GuideTopic(R.string.guide_windows) {
                GuideText(R.string.guide_window_steps)
                GuideVideoButton(GuideVideo.Dock) { video = GuideVideo.Dock }
            }
            GuideTopic(R.string.guide_focus) {
                GuideText(R.string.guide_focus_steps)
                GuideVideoButton(GuideVideo.Wellbeing) { video = GuideVideo.Wellbeing }
            }
            GuideTopic(R.string.focus_usage_periods) {
                GuideText(R.string.guide_schedule_steps)
                GuideVideoButton(GuideVideo.Wellbeing) { video = GuideVideo.Wellbeing }
            }
            GuideTopic(R.string.guide_system) {
                GuideText(R.string.guide_system_steps)
                GuideVideoButton(GuideVideo.System) { video = GuideVideo.System }
            }
        }
    }
    video?.let { GuideVideoDialog(it, onDismiss = { video = null }) }
}

@Composable
private fun GuideTopic(@StringRes title: Int, content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    SettingsItem(
        title = stringResource(title),
        onClick = { expanded = !expanded },
        trailing = {
            Icon(
                imageVector = TekitIcons.ChevronRight,
                contentDescription = stringResource(
                    if (expanded) R.string.guide_collapse else R.string.guide_expand,
                ),
                modifier = Modifier.rotate(if (expanded) 90f else 0f),
            )
        },
    )
    if (expanded) SectionRow { content() }
}

@Composable
private fun GuideText(@StringRes text: Int) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun GuideVideoButton(video: GuideVideo, onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        ButtonIcon(TekitIcons.Play)
        Text(stringResource(video.title))
    }
}

@Composable
private fun GuideVideoDialog(video: GuideVideo, onDismiss: () -> Unit) {
    var failed by rememberSaveable { mutableStateOf(false) }
    val label = stringResource(video.title)
    AlertDialog(
        modifier = Modifier.widthIn(max = 800.dp).fillMaxWidth(0.94f),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        onDismissRequest = onDismiss,
        title = { Text(label) },
        text = {
            if (failed) {
                GuideText(R.string.guide_video_error)
            } else {
                AndroidView(
                    modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                    factory = { context ->
                        VideoView(context).apply {
                            contentDescription = label
                            setMediaController(MediaController(context))
                            setOnErrorListener { _, _, _ ->
                                failed = true
                                true
                            }
                            setVideoURI(
                                Uri.parse("android.resource://${context.packageName}/${video.resource}"),
                            )
                            start()
                        }
                    },
                    onRelease = { it.stopPlayback() },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.install_close)) }
        },
    )
}

private enum class GuideVideo(@StringRes val title: Int, @RawRes val resource: Int) {
    Recovery(R.string.guide_watch_recovery, R.raw.guide_companion_recovery),
    Update(R.string.guide_watch_update, R.raw.guide_update),
    Dock(R.string.guide_watch_dock, R.raw.guide_dock),
    Install(R.string.guide_watch_install, R.raw.guide_install),
    Wellbeing(R.string.guide_watch_wellbeing, R.raw.guide_wellbeing),
    System(R.string.guide_watch_system, R.raw.guide_system),
}

private const val RELEASES_URL = "https://gitee.com/hi-flysoft/study/releases"
