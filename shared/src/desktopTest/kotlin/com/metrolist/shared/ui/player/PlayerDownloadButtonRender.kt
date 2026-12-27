@file:OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)

package com.metrolist.shared.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil3.PlatformContext
import coil3.SingletonImageLoader
import com.metrolist.shared.api.artwork.AnimatedArtworkService
import com.metrolist.shared.api.lyrics.LyricsFetcher
import com.metrolist.shared.api.lyrics.LyricsTranslationClient
import com.metrolist.shared.api.musicvideo.MusicVideoResolver
import com.metrolist.shared.cast.CastState
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.playback.LocalPlayerSession
import com.metrolist.shared.playback.MusicQueueEntry
import com.metrolist.shared.playback.MusicQueueState
import com.metrolist.shared.playback.PlayerSession
import com.metrolist.shared.playback.SleepTimerState
import com.metrolist.shared.repository.LyricsRepository
import com.metrolist.shared.settings.PlayerType
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.ui.components.EXPANDED_ANCHOR
import com.metrolist.shared.ui.components.rememberBottomSheetState
import com.metrolist.shared.ui.theme.MetrolistTheme
import com.metrolist.shared.viewmodels.PlayerPlatformServices
import com.metrolist.shared.viewmodels.PlayerViewModel
import com.russhwolf.settings.MapSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.awt.Color
import java.awt.GradientPaint
import java.awt.image.BufferedImage
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals

/** Test branch only: runs the real PlayerScreen on a made-up session and saves pictures. */
class PlayerDownloadButtonRender {
    private val outDir = File("build/button-pictures").apply { mkdirs() }

    private val mainThread = Executors.newSingleThreadExecutor { Thread(it, "test-main").apply { isDaemon = true } }.asCoroutineDispatcher()

    private fun song(
        id: String,
        title: String,
        isLocal: Boolean = false,
    ) = SongItem(
        id = id,
        title = title,
        artists = listOf(ArtistTiny(id = null, name = "Test Artist")),
        thumbnail = cover(id),
        album = null,
        duration = 180L,
        isLocal = isLocal,
    )

    private fun cover(id: String): String {
        val image = BufferedImage(600, 600, BufferedImage.TYPE_INT_RGB)
        val hue = (id.hashCode() and 0xff) / 255f
        image.createGraphics().apply {
            paint = GradientPaint(0f, 0f, Color.getHSBColor(hue, .55f, .85f), 600f, 600f, Color.getHSBColor(hue + .2f, .7f, .4f))
            fillRect(0, 0, 600, 600)
            dispose()
        }
        return File.createTempFile("cover-$id", ".png").also { ImageIO.write(image, "png", it) }.absolutePath
    }

    private inline fun <reified T> fake(crossinline answer: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java),
            InvocationHandler { proxy, method, args ->
                val given = args ?: emptyArray()
                when (method.name) {
                    "hashCode" -> return@InvocationHandler System.identityHashCode(proxy)
                    "equals" -> return@InvocationHandler proxy === given.getOrNull(0)
                    "toString" -> return@InvocationHandler "fake"
                }
                val value = answer(method.name, given)
                when {
                    value != null -> value
                    method.isDefault -> InvocationHandler.invokeDefault(proxy, method, *given)
                    method.returnType == Boolean::class.javaPrimitiveType -> false
                    method.returnType == Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            },
        ) as T

    private class Player(
        val first: SongItem,
        val second: SongItem,
    ) {
        val current = MutableStateFlow<SongItem?>(first)
        val progress = MutableStateFlow(0.1f)
        val position = MutableStateFlow(18_000L)
        val queue =
            MutableStateFlow(MusicQueueState(listOf(MusicQueueEntry(1, first), MusicQueueEntry(2, second)), currentIndex = 0))
        val downloaded = MutableStateFlow(emptySet<String>())
        val asked = mutableListOf<SongItem>()

        fun at(share: Float) {
            progress.value = share
            position.value = (share * 180_000).toLong()
        }

        fun next() {
            queue.value = queue.value.copy(currentIndex = 1)
            current.value = second
            at(0.02f)
        }
    }

    private fun play(
        first: SongItem = song("one", "First Song"),
        type: PlayerType = PlayerType.MODERN,
        steps: DesktopComposeUiTest.(Player) -> Unit,
    ) {
        Dispatchers.setMain(mainThread)
        Settings.replaceSharedForTest(Settings(MapSettings()))
        Settings.shared.playerType = type
        val player = Player(first, song("two", "Second Song"))
        val no = MutableStateFlow(false)
        val none = MutableStateFlow(null)
        val session =
            fake<PlayerSession> { name, _ ->
                when (name.removePrefix("get").replaceFirstChar(Char::lowercase)) {
                    "currentSong" -> player.current
                    "isPlaying", "isConnected", "canSkipNext", "wantsPlaybackState" -> MutableStateFlow(true)
                    "isReconnecting", "isPlaybackLoading", "shuffleModeEnabled", "isQueueLoading", "isVideoModeActive",
                    "isVideoModeResolving", "isVideoViewerVisible",
                    -> no
                    "volume", "playbackSpeedFlow" -> MutableStateFlow(1f)
                    "currentPosition" -> player.position
                    "bufferedPosition" -> player.position
                    "duration" -> MutableStateFlow(180_000L)
                    "progress", "bufferedProgress" -> player.progress
                    "repeatMode" -> MutableStateFlow(0)
                    "queueSongs" -> MutableStateFlow(listOf(player.first, player.second))
                    "queueState" -> player.queue
                    "currentMediaItemIndex" -> MutableStateFlow(0)
                    "queueTitle", "currentPlaybackResource", "videoPlaybackResource" -> none
                    "queueChips", "castDevices" -> MutableStateFlow(emptyList<Any>())
                    "sleepTimerState" -> MutableStateFlow(SleepTimerState())
                    "castState" -> MutableStateFlow(CastState())
                    "currentPositionMs" -> player.position.value
                    else -> null
                }
            }
        val downloader: (List<SongItem>) -> Unit = { player.asked += it }
        val platform =
            fake<PlayerPlatform> { name, _ ->
                when (name) {
                    "getSupportsVideoPlayback", "getSupportsCasting" -> true
                    "downloadedSongIds" -> player.downloaded.value
                    "rememberSongDownloader", "rememberPlaylistAdder" -> downloader
                    "artworkCrossfade" -> PlayerArtworkCrossfade()
                    "rememberCastDialogLauncher", "rememberLyricsFilePicker" -> ({ })
                    else -> null
                }
            }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> println("ignored: $e") })
        val client = HttpClient(MockEngine { error("offline") })
        val viewModel =
            PlayerViewModel(
                session,
                SingletonImageLoader.get(PlatformContext.INSTANCE),
                PlatformContext.INSTANCE,
                fake<PlayerPlatformServices> { _, _ -> null },
                LyricsRepository(fake<LyricsFetcher> { _, _ -> null }, LyricsTranslationClient(client)),
                AnimatedArtworkService(client),
                MusicVideoResolver(),
                scope,
            )
        try {
            runDesktopComposeUiTest(width = 1080, height = 2340) {
                mainClock.autoAdvance = false
                setContent {
                    CompositionLocalProvider(
                        LocalDensity provides Density(2.7f),
                        LocalPlayerPlatform provides platform,
                        LocalPlayerSession provides session,
                    ) {
                        MetrolistTheme(darkTheme = true, seedColor = androidx.compose.ui.graphics.Color(0xFFED5564)) {
                            Box(Modifier.fillMaxSize()) {
                                PlayerScreen(
                                    viewModel = viewModel,
                                    bottomSheetState =
                                        rememberBottomSheetState(0.dp, 866.dp, initialAnchor = EXPANDED_ANCHOR),
                                )
                            }
                        }
                    }
                }
                settle()
                steps(player)
            }
        } finally {
            scope.cancel()
            Settings.replaceSharedForTest(null)
            Dispatchers.resetMain()
        }
    }

    private fun DesktopComposeUiTest.settle() =
        repeat(30) {
            Thread.sleep(40)
            mainClock.advanceTimeBy(100)
        }

    private fun DesktopComposeUiTest.buttons(): Int = onAllNodesWithContentDescription("Download").fetchSemanticsNodes().size

    private fun DesktopComposeUiTest.picture(name: String) {
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(outDir, "$name.png"))
    }

    @Test
    fun modernPlayer() =
        play { player ->
            picture("modern-1-before-a-third")
            assertEquals(0, buttons(), "no button before a third")
            player.at(0.34f)
            settle()
            picture("modern-2-after-a-third")
            assertEquals(1, buttons(), "button after a third")
            onNodeWithContentDescription("Download").performClick()
            settle()
            assertEquals(listOf("one"), player.asked.map { it.id }, "one tap asks for this song")
            player.next()
            for (attempt in 0 until 10) {
                settle()
                if (onAllNodesWithText("Second Song").fetchSemanticsNodes().isNotEmpty()) break
            }
            assertEquals(true, onAllNodesWithText("Second Song").fetchSemanticsNodes().isNotEmpty(), "second song on screen")
            picture("modern-3-next-song")
            assertEquals(0, buttons(), "gone with the next song")
            assertEquals(1, player.asked.size)
        }

    @Test
    fun ignoredButtonDownloadsNothing() =
        play { player ->
            player.at(0.9f)
            settle()
            assertEquals(1, buttons())
            player.next()
            settle()
            assertEquals(0, buttons())
            assertEquals(0, player.asked.size)
        }

    @Test
    fun classicPlayer() =
        play(type = PlayerType.CLASSIC) { player ->
            assertEquals(0, buttons())
            player.at(0.5f)
            settle()
            picture("classic-after-a-third")
            assertEquals(1, buttons())
            onNodeWithContentDescription("Download").performClick()
            assertEquals(listOf("one"), player.asked.map { it.id })
        }

    @Test
    fun downloadedSongShowsNoButton() =
        play { player ->
            player.downloaded.value = setOf("one")
            player.at(0.5f)
            settle()
            assertEquals(0, buttons())
        }

    @Test
    fun localSongShowsNoButton() =
        play(first = song("local_1", "Local Song", isLocal = true)) { player ->
            player.at(0.5f)
            settle()
            assertEquals(0, buttons())
        }
}
