package com.rikumi.colorosmod

import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import io.github.suqi8.coui.kmp.theme.COUITheme
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class SettingsPageEntry(val id: Long, val route: String?) {
    companion object {
        const val HOME_ID = 0L
        const val TABLET_DESKTOP_KEY = -1L
    }
}

/** UI-only state: Home has a stable ID; every new destination gets its own saved state. */
internal class SettingsNavigator private constructor(
    initialEntries: List<SettingsPageEntry>,
    private var nextId: Long,
) {
    var entries by mutableStateOf(initialEntries)
        private set

    private val retired = mutableSetOf<Long>()

    fun openCategory(route: String?, expectedId: Long? = null) {
        if (expectedId != null && entries.last().id != expectedId) return
        val root = entries.first()
        val category = if (route == null) null else {
            entries.getOrNull(1)?.takeIf { it.route == route } ?: newEntry(route)
        }
        replace(if (category == null) listOf(root) else listOf(root, category))
    }

    fun push(expectedId: Long, route: String) {
        val current = entries.last()
        if (current.id == expectedId && current.route != route) {
            replace(entries + newEntry(route))
        }
    }

    fun pop(expectedId: Long = entries.last().id) {
        if (entries.size > 1 && entries.last().id == expectedId) {
            replace(entries.dropLast(1))
        }
    }

    fun discardRetired(present: Set<Long>, holder: SaveableStateHolder) {
        val iterator = retired.iterator()
        while (iterator.hasNext()) {
            val id = iterator.next()
            if (id !in present) {
                holder.removeState(id)
                iterator.remove()
            }
        }
    }

    private fun newEntry(route: String) = SettingsPageEntry(nextId++, route)

    private fun replace(next: List<SettingsPageEntry>) {
        if (next == entries) return
        val retained = next.mapTo(mutableSetOf()) { it.id }
        entries.filterNot { it.id in retained }.forEach { retired.add(it.id) }
        entries = next
    }

    companion object {
        private val Saver = listSaver<SettingsNavigator, Any>(
            save = { navigator ->
                buildList {
                    add(navigator.nextId)
                    navigator.entries.forEach { entry ->
                        add(entry.id)
                        add(entry.route.orEmpty())
                    }
                }
            },
            restore = { saved ->
                val entries = saved.drop(1).chunked(2).map { (id, route) ->
                    SettingsPageEntry(id as Long, (route as String).ifEmpty { null })
                }
                SettingsNavigator(entries, saved.first() as Long)
            },
        )

        @Composable
        fun remember() = rememberSaveable(saver = Saver) {
            SettingsNavigator(listOf(SettingsPageEntry(SettingsPageEntry.HOME_ID, null)), 1L)
        }
    }
}

@Composable
internal fun rememberSettingsNavigator() = SettingsNavigator.remember()

private data class SettingsPageMotion(
    val from: SettingsPageEntry,
    val to: SettingsPageEntry,
    val back: Boolean,
)

/** An opaque foreground and a parallax background share the same drag/settle pixel offset. */
@Composable
internal fun SettingsPageHost(
    navigator: SettingsNavigator,
    pageStates: SaveableStateHolder,
    tablet: Boolean,
    content: @Composable (SettingsPageEntry) -> Unit,
) {
    val entries = navigator.entries
    var displayedStack by remember { mutableStateOf(entries) }
    var motion by remember { mutableStateOf<SettingsPageMotion?>(null) }
    // A committed predictive gesture continues from its drag offset in the same motion.
    var committedGesture by remember { mutableStateOf<SettingsPageMotion?>(null) }
    var width by remember { mutableIntStateOf(1) }
    val offset = remember { Animatable(0f) }
    val easing = remember { CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f) }

    LaunchedEffect(entries) {
        val target = entries.last()
        val gesture = committedGesture
        committedGesture = null
        if (gesture != null && gesture === motion && gesture.to == target) {
            displayedStack = entries
            val destination = maxOf(width.toFloat(), offset.value)
            val remaining = abs(destination - offset.value) / width.coerceAtLeast(1)
            offset.animateTo(destination, tween((300 * remaining).roundToInt().coerceIn(1, 300), easing = easing))
        } else {
            // If a user navigates during an animation, its destination is now
            // the foreground of the next transition. Do not replay the older frame.
            val from = displayedStack.last()
            val back = displayedStack.any { it == target }
            offset.snapTo(0f)
            if (from != target) {
                motion = SettingsPageMotion(from, target, back)
                displayedStack = entries
                offset.animateTo(width.toFloat(), tween(300, easing = easing))
            }
        }
        displayedStack = entries
        motion = null
    }

    SettingsPredictiveBackHandler(
        enabled = entries.size > 1,
        onPress = { navigator.pop() },
    ) { events ->
        val stack = navigator.entries
        if (stack.size < 2) return@SettingsPredictiveBackHandler
        val from = stack.last()
        val to = stack[stack.lastIndex - 1]
        val preview = SettingsPageMotion(from, to, back = true)
        var startX: Float? = null
        var touchDirection = 1f
        try {
            offset.snapTo(0f)
            displayedStack = stack
            motion = preview
            events.collect { event ->
                if (motion !== preview) return@collect
                if (startX == null) {
                    startX = event.touchX
                    touchDirection = if (event.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
                }
                val distance = ((event.touchX - startX) * touchDirection).coerceAtLeast(0f)
                // Either edge reveals the lower page on the left.
                offset.snapTo(distance)
            }
            if (motion === preview && navigator.entries == stack) {
                committedGesture = preview
                navigator.pop(from.id)
            }
        } catch (cancelled: CancellationException) {
            if (motion === preview && navigator.entries == stack) {
                withContext(NonCancellable) {
                    try {
                        offset.animateTo(0f, tween(200, easing = easing))
                    } finally {
                        if (motion === preview && navigator.entries == stack) motion = null
                    }
                }
            }
            throw cancelled
        }
    }

    val activeMotion = motion
    // The lower page is drawn first. Stable keys keep the foreground composition when dragging starts.
    val pages = if (activeMotion == null) listOf(displayedStack.last())
        else if (activeMotion.back) listOf(activeMotion.to, activeMotion.from)
        else listOf(activeMotion.from, activeMotion.to)
    SideEffect { navigator.discardRetired(pages.mapTo(mutableSetOf()) { it.id }, pageStates) }
    val background = COUITheme.colorScheme.surface.copy(alpha = 1f)
    Box(Modifier.fillMaxSize().background(background).clipToBounds().onSizeChanged { width = it.width.coerceAtLeast(1) }) {
        pages.forEach { page ->
            key(page) {
                Box(
                    Modifier.fillMaxSize().graphicsLayer {
                        val lowerBackPage = activeMotion?.back == true && page == activeMotion.to
                        val distance = abs(offset.value).coerceAtMost(width.toFloat())
                        // Lower page: -width/4 -> 0, moving 1px for every 4px of foreground travel.
                        alpha = if (lowerBackPage) distance / width else 1f
                        translationX = when {
                            activeMotion == null -> 0f
                            lowerBackPage -> (distance - width) / 4f
                            activeMotion.back && page == activeMotion.from -> offset.value
                            !activeMotion.back && page == activeMotion.to -> width - offset.value
                            else -> 0f
                        }
                    }.background(background),
                ) {
                    val saveKey = if (tablet && page.route == null) SettingsPageEntry.TABLET_DESKTOP_KEY else page.id
                    pageStates.SaveableStateProvider(saveKey) { content(page) }
                }
            }
        }
    }
}

/** Include onBackStarted: Activity Compose's progress-only flow omits the initial touch position. */
@Composable
private fun SettingsPredictiveBackHandler(
    enabled: Boolean,
    onPress: () -> Unit,
    onBack: suspend (Flow<BackEventCompat>) -> Unit,
) {
    val dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
    val lifecycle = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val currentOnBack by rememberUpdatedState(onBack)
    val currentOnPress by rememberUpdatedState(onPress)
    val callback = remember {
        object : OnBackPressedCallback(enabled) {
            var channel: Channel<BackEventCompat>? = null
            var job: Job? = null

            fun begin(initial: BackEventCompat? = null): Channel<BackEventCompat> {
                val previousJob = job
                previousJob?.cancel()
                channel?.cancel()
                val next = Channel<BackEventCompat>(Channel.UNLIMITED)
                channel = next
                initial?.let { next.trySend(it) }
                job = scope.launch {
                    previousJob?.join()
                    currentOnBack(next.consumeAsFlow())
                }
                return next
            }

            override fun handleOnBackStarted(backEvent: BackEventCompat) { begin(backEvent) }
            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                channel?.trySend(backEvent)
            }
            override fun handleOnBackPressed() {
                val active = channel
                if (active == null) currentOnPress() else active.close()
                channel = null
            }
            override fun handleOnBackCancelled() {
                channel?.cancel()
                channel = null
                job?.cancel()
            }
        }
    }
    SideEffect { callback.isEnabled = enabled }
    DisposableEffect(dispatcher, lifecycle) {
        dispatcher.addCallback(lifecycle, callback)
        onDispose {
            callback.remove()
            callback.handleOnBackCancelled()
        }
    }
}
