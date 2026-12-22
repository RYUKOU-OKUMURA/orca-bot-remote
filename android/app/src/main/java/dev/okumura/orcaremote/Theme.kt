package dev.okumura.orcaremote

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Shapes
import androidx.compose.material3.SheetState
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

// Orca 1.4.266, out/mobile-web/assets/48f50a112c3adef7131b9cb209e7d2ac6d44e71e16a16c832b65052a67ddfe0d.js
private val DarkColors = darkColorScheme(
    background = Color(0xFF0A0A0A), // bgBase
    surface = Color(0xFF171717), // bgPanel
    surfaceContainerLow = Color(0xFF1F1F1F), // composerSurface
    surfaceContainer = Color(0xFF262626), // bgRaised for strips, panels and bubbles
    surfaceContainerHigh = Color(0xFF262626), // bgRaised
    secondaryContainer = Color(0xFF404040), // Lighten bgRaised for what stands out from it, like a chosen answer.
    onSecondaryContainer = Color(0xFFFAFAFA), // textPrimary
    onBackground = Color(0xFFFAFAFA), // textPrimary
    onSurface = Color(0xFFFAFAFA), // textPrimary
    onSurfaceVariant = Color(0xFFACACAC), // textSecondary
    primary = Color(0xFF3276F2), // accentBlue
    onPrimary = Color(0xFF0A0A0A), // bgBase gives 4.72:1 on accentBlue (onAccent gives 4.19:1).
    tertiary = Color(0xFFFB923C), // Lighten agentQuestion to reach 4.5:1 on secondaryContainer.
    outline = Color(0xFF737373), // inputBorder
    outlineVariant = Color(0x12FFFFFF), // borderSubtle, 7% alpha rounded to a byte
    error = Color(0xFFFF6568), // statusRed
)

private val LightColors = lightColorScheme(
    background = Color(0xFFFFFFFF), // bgBase
    surface = Color(0xFFFAFAFA), // bgPanel
    surfaceContainerLow = Color(0xFFFFFFFF), // composerSurface
    surfaceContainer = Color(0xFFF5F5F5), // bgRaised for strips, panels and bubbles
    surfaceContainerHigh = Color(0xFFF5F5F5), // bgRaised
    secondaryContainer = Color(0xFFE5E5E5), // borderSubtle as a fill for what stands out from bgRaised, like a chosen answer
    onSecondaryContainer = Color(0xFF0A0A0A), // textPrimary
    onBackground = Color(0xFF0A0A0A), // textPrimary
    onSurface = Color(0xFF0A0A0A), // textPrimary
    onSurfaceVariant = Color(0xFF636363), // Darken textSecondary to reach 4.5:1 on secondaryContainer.
    primary = Color(0xFF225BE3), // accentBlue
    onPrimary = Color(0xFFFFFFFF), // onAccent
    tertiary = Color(0xFFB9380A), // Darken agentQuestion to reach 4.5:1 on secondaryContainer.
    outline = Color(0xFF737373), // inputBorder
    outlineVariant = Color(0xFFE5E5E5), // borderSubtle
    error = Color(0xFFD90014), // Darken statusRed to reach 4.5:1 on surfaceContainer.
)

internal val orcaAccentText: Color
    @Composable get() = if (isSystemInDarkTheme()) {
        Color(0xFF8AB4F8) // skillToken for text since accentBlue falls below 4.5:1 on bgPanel and bgRaised.
    } else {
        MaterialTheme.colorScheme.primary // accentBlue
    }

/** The ground under what waits for the owner's answer. */
internal val waitingTint: Color
    @Composable get() = MaterialTheme.colorScheme.run {
        tertiary.copy(alpha = if (isSystemInDarkTheme()) 0.12f else 0.1f).compositeOver(background)
    }

private val OrcaShapes = Shapes(
    extraSmall = RoundedCornerShape(12.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

internal val OrcaInset = 16.dp
internal val OrcaGap = 12.dp

/** Gap between a screen's sections; items inside a section keep [OrcaInset]. */
internal val OrcaSection = 32.dp

/** Lists of ListRow: the row's own 8dp padding brings its icon to the same 16dp edge as the page title. */
internal val OrcaRowListPadding = PaddingValues(8.dp)

private val OrcaType = Typography().run {
    copy(
        bodyLarge = bodyLarge.copy(fontSize = 18.sp, lineHeight = 28.sp, letterSpacing = 0.sp),
        bodyMedium = bodyMedium.copy(fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.sp),
        bodySmall = bodySmall.copy(fontSize = 14.sp, lineHeight = 21.sp, letterSpacing = 0.sp),
        titleLarge = titleLarge.copy(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = titleMedium.copy(fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
        labelLarge = labelLarge.copy(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
        headlineSmall = headlineSmall.copy(fontWeight = FontWeight.SemiBold),
    )
}

@Composable
internal fun OrcaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        typography = OrcaType,
        shapes = OrcaShapes,
        content = content,
    )
}

/** Sheets arrive in 300ms slowing down and leave in 200ms; everything inside them keeps the app's own motion. */
private object SheetMotion : MotionScheme by MotionScheme.standard() {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = tween(300, easing = LinearOutSlowInEasing)
    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = tween(200)
}

/** What every bottom sheet shares: its motion, and the dark behind it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SheetFrame(
    state: SheetState, close: () -> Unit, modifier: Modifier = Modifier, container: Color = MaterialTheme.colorScheme.surface,
    handle: (@Composable () -> Unit)? = { SheetHandle() }, insets: @Composable () -> WindowInsets = { BottomSheetDefaults.modalWindowInsets },
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    MaterialTheme(colors, SheetMotion, MaterialTheme.shapes, MaterialTheme.typography) {
        ModalBottomSheet(
            onDismissRequest = close,
            modifier = modifier,
            sheetState = state,
            containerColor = container,
            contentColor = colors.onSurface,
            scrimColor = Color.Black.copy(alpha = if (isSystemInDarkTheme()) 0.6f else 0.32f),
            dragHandle = handle,
            contentWindowInsets = insets,
        ) { ProvideTextStyle(MaterialTheme.typography.bodyLarge) { content() } }
    }
}

@Composable
internal fun SheetHandle() = Box(Modifier.height(20.dp), contentAlignment = Alignment.Center) {
    Box(Modifier.size(32.dp, 4.dp).background(MaterialTheme.colorScheme.outline, CircleShape))
}

/**
 * The app's bottom sheet: as tall as its content, never over the status bar, and scrolling once it is full.
 * [content] gets a way to slide the sheet out before doing what comes next.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrcaSheet(close: () -> Unit, content: @Composable ColumnScope.(leave: (then: () -> Unit) -> Unit) -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    // A second press while the sheet slides out must not do it twice.
    var leaving by remember { mutableStateOf(false) }
    SheetFrame(state, close, Modifier.statusBarsPadding().padding(top = 24.dp)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            content { then ->
                if (!leaving) {
                    leaving = true
                    scope.launch { state.hide() }.invokeOnCompletion {
                        close()
                        then()
                    }
                }
            }
        }
    }
}

/** Every button in the app shares one height so stacked choices, forms and the composer line up. */
private val OrcaButtonHeight = 52.dp

@Composable
internal fun OrcaButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) = Button(
    onClick = onClick,
    modifier = modifier.heightIn(min = OrcaButtonHeight),
    enabled = enabled,
    shape = MaterialTheme.shapes.medium,
    content = content,
)

@Composable
internal fun OrcaOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = OrcaButtonHeight),
        enabled = enabled,
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onSurface),
        border = BorderStroke(1.dp, if (enabled) colors.outline else colors.outlineVariant),
        content = content,
    )
}

/** [flush] drops the side padding so a link sits on the page's 16dp edge instead of 12dp inside it. */
@Composable
internal fun OrcaTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    flush: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        enabled = enabled,
        contentPadding = if (flush) PaddingValues(vertical = 8.dp) else ButtonDefaults.TextButtonContentPadding,
        colors = ButtonDefaults.textButtonColors(contentColor = orcaAccentText),
        content = content,
    )
}
