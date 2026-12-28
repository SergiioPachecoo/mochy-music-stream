package com.sona.music

import android.os.Handler
import android.os.Looper
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.media.model.MediaPlaybackStyle
import androidx.car.app.media.model.MediaPlaybackTemplate
import androidx.car.app.model.Action
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Chip
import androidx.car.app.model.ChipSection
import androidx.car.app.model.ChipStyle
import androidx.car.app.model.CondensedItem
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridSection
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.Row
import androidx.car.app.model.RowSection
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.SectionHeader
import androidx.car.app.model.SectionedItemTemplate
import androidx.car.app.model.Shape
import androidx.car.app.model.SpotlightSection
import androidx.car.app.model.StrokeCap
import androidx.car.app.model.Tab
import androidx.car.app.model.TabContents
import androidx.car.app.model.TabStyle
import androidx.car.app.model.TabTemplate
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

private fun tintedCarIcon(ctx: CarContext, resId: Int, color: CarColor? = null): CarIcon {
    val compat = IconCompat.createWithResource(ctx, resId)
    return if (color != null) {
        CarIcon.createTintedIcon(compat, color)
    } else {
        CarIcon.createTintedIcon(compat)
    }
}

private fun coverCarIcon(
    ctx: CarContext,
    rawCover: String,
    fallbackNode: String,
    onLoaded: () -> Unit
): CarIcon = SonaCarArtCache.getOriginalIcon(ctx, rawCover, fallbackNode, onLoaded)

/**
 * 4-tab SONA Android Auto Home screen using TabTemplate + SectionedItemTemplate.
 * Progressively enhances with Car App Library 1.9 SpotlightSection, ChipSection,
 * TabStyle pill tabs, and global Search tab action on API 9+ hosts, while working
 * cleanly on Car App API 8 hosts as well.
 */
class SonaCarHomeScreen(carContext: CarContext) : Screen(carContext) {

    companion object {
        private const val TAB_HOME = "tab_home"
        private const val TAB_MAXI = "tab_maxiflaix"
        private const val TAB_RADIOS = "tab_radios"
        private const val TAB_LISTS = "tab_lists"
    }

    private var activeTabId: String = TAB_HOME
    private val mainHandler = Handler(Looper.getMainLooper())
    private var refreshScheduled = false

    private val refreshListener: () -> Unit = { scheduleInvalidate() }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                SonaBridgeBus.loadCachedLibrary(carContext.applicationContext)
                SonaBridgeBus.addCarRefreshListener(refreshListener)
                scheduleInvalidate()
            }

            override fun onStop(owner: LifecycleOwner) {
                SonaBridgeBus.removeCarRefreshListener(refreshListener)
            }
        })
    }

    private fun scheduleInvalidate() {
        if (refreshScheduled) return
        refreshScheduled = true
        mainHandler.postDelayed({
            refreshScheduled = false
            try { invalidate() } catch (_: Exception) {}
        }, 120L)
    }

    private fun playAndOpenNowPlaying(kind: String, id: String) {
        SonaBridgeBus.playFromCar(carContext.applicationContext, kind, id)
        if (screenManager.top !is SonaCarNowPlayingScreen) {
            screenManager.push(SonaCarNowPlayingScreen(carContext))
        }
    }

    override fun onGetTemplate(): Template {
        val lib = SonaBridgeBus.library
        val pb = SonaBridgeBus.playback
        val isApi9 = carContext.carAppApiLevel >= 9

        val contentTemplate = when (activeTabId) {
            TAB_MAXI -> buildMaxiFlaixContent(lib, isApi9)
            TAB_RADIOS -> buildRadiosContent(lib, isApi9)
            TAB_LISTS -> buildListsContent(lib, isApi9)
            else -> buildHomeContent(lib, pb, isApi9)
        }

        val tabBuilder = TabTemplate.Builder(object : TabTemplate.TabCallback {
            override fun onTabSelected(tabContentId: String) {
                if (activeTabId != tabContentId) {
                    activeTabId = tabContentId
                    invalidate()
                }
            }
        })
            .setHeaderAction(Action.APP_ICON)
            .addTab(
                Tab.Builder()
                    .setContentId(TAB_HOME)
                    .setTitle("Inicio")
                    .setIcon(tintedCarIcon(carContext, R.drawable.ic_car_home))
                    .build()
            )
            .addTab(
                Tab.Builder()
                    .setContentId(TAB_MAXI)
                    .setTitle("MaxiFlaix")
                    .setIcon(tintedCarIcon(carContext, R.drawable.ic_car_maxiflaix))
                    .build()
            )
            .addTab(
                Tab.Builder()
                    .setContentId(TAB_RADIOS)
                    .setTitle("Radios")
                    .setIcon(tintedCarIcon(carContext, R.drawable.ic_car_radio))
                    .build()
            )
            .addTab(
                Tab.Builder()
                    .setContentId(TAB_LISTS)
                    .setTitle("Listas")
                    .setIcon(tintedCarIcon(carContext, R.drawable.ic_car_lists))
                    .build()
            )
            .setActiveTabContentId(activeTabId)
            .setTabContents(TabContents.Builder(contentTemplate).build())

        if (isApi9) {
            tabBuilder.setStyle(
                TabStyle.Builder()
                    .setSelectedBackgroundColor(CarColor.PRIMARY)
                    .setTextColor(CarColor.DEFAULT)
                    .setShape(Shape.CORNER_FULL)
                    .build()
            )
            tabBuilder.setEndAction(
                Action.Builder()
                    .setIcon(tintedCarIcon(carContext, R.drawable.ic_car_search))
                    .setOnClickListener { screenManager.push(SonaCarSearchScreen(carContext)) }
                    .build()
            )
        }

        return tabBuilder.build()
    }

    private fun attachApi8QuickActions(builder: SectionedItemTemplate.Builder, isApi9: Boolean) {
        if (!isApi9) {
            builder.addAction(
                Action.Builder()
                    .setTitle("Reproductor")
                    .setIcon(tintedCarIcon(carContext, R.drawable.ic_car_queue))
                    .setOnClickListener { screenManager.push(SonaCarNowPlayingScreen(carContext)) }
                    .build()
            )
            builder.addAction(
                Action.Builder()
                    .setIcon(tintedCarIcon(carContext, R.drawable.ic_car_search))
                    .setOnClickListener { screenManager.push(SonaCarSearchScreen(carContext)) }
                    .build()
            )
        }
    }

    private fun buildHomeContent(
        lib: LibrarySnapshot,
        pb: PlaybackSnapshot,
        isApi9: Boolean
    ): SectionedItemTemplate {
        val builder = SectionedItemTemplate.Builder()
        var sectionsAdded = 0

        if (isApi9) {
            val defaultChipStyle = ChipStyle.Builder()
                .setOutlineColor(CarColor.PRIMARY)
                .setShape(Shape.CORNER_FULL)
                .build()
            val accentChipStyle = ChipStyle.Builder()
                .setBackgroundColor(CarColor.PRIMARY)
                .setContentColor(CarColor.DEFAULT)
                .setShape(Shape.CORNER_FULL)
                .build()

            val latestProg = SonaBridgeBus.getLatestInProgressMaxi()
            val chips = ChipSection.Builder()
                .setStyle(defaultChipStyle)
                .addItem(
                    Chip.Builder()
                        .setTitle(
                            if (latestProg != null) "Continuar ${SonaBridgeBus.formatDurationMinSec(latestProg.second.positionSec)}"
                            else "Última MaxiFlaix"
                        )
                        .setSelected(true)
                        .setStyle(accentChipStyle)
                        .setOnClickListener {
                            playAndOpenNowPlaying("maxiflaix", latestProg?.first?.id ?: "__latest__")
                        }
                        .build()
                )
                .addItem(
                    Chip.Builder()
                        .setTitle("Aleatoria 1h")
                        .setOnClickListener { playAndOpenNowPlaying("maxiflaix", "__random__") }
                        .build()
                )
                .addItem(
                    Chip.Builder()
                        .setTitle("LOS40 Urban")
                        .setOnClickListener { playAndOpenNowPlaying("radio", "es_los40_urban") }
                        .build()
                )
                .addItem(
                    Chip.Builder()
                        .setTitle("Flaix FM")
                        .setOnClickListener { playAndOpenNowPlaying("radio", "es_flaix_fm") }
                        .build()
                )
                .build()
            builder.addSection(chips)
            sectionsAdded++

            // SpotlightSection requires at least 3 items in Car App Library 1.9.0-alpha04
            val spotlightSource = if (lib.recent.size >= 3) lib.recent.take(4) else lib.radios.take(4)
            if (spotlightSource.size >= 3) {
                val heroCover = if (pb.cover.isNotBlank()) pb.cover else spotlightSource.first().cover
                val heroIcon = coverCarIcon(carContext, heroCover, "recent") { scheduleInvalidate() }
                val spotBuilder = SpotlightSection.Builder(heroIcon)
                    .setSectionHeader(
                        SectionHeader.Builder(
                            if (lib.recent.size >= 3) "Retoma al instante" else "En directo ahora"
                        )
                            .setSubtitle(
                                if (pb.isPlaying && pb.title.isNotBlank()) "Sonando: ${pb.title}" else "SONA · Acceso rápido"
                            )
                            .build()
                    )
                    .setIncompleteLastColumnStrategy(SpotlightSection.INCOMPLETE_LAST_COLUMN_TRUNCATE)

                spotlightSource.forEach { entry ->
                    spotBuilder.addItem(
                        CondensedItem.Builder()
                            .setTitle(entry.title.ifBlank { "SONA" })
                            .setText(
                                if (entry.type == "maxiflaix") SonaBridgeBus.getMaxiStatusSubtitle(entry)
                                else entry.artist.ifBlank { "En directo" }
                            )
                            .setLeadingImage(
                                coverCarIcon(carContext, entry.cover, "recent") { scheduleInvalidate() },
                                CondensedItem.IMAGE_TYPE_MEDIUM
                            )
                            .setOnClickListener { playAndOpenNowPlaying(entry.kind, entry.id) }
                            .build()
                    )
                }
                builder.addSection(spotBuilder.build())
                sectionsAdded++
            }
        } else {
            val quickRows = RowSection.Builder().setTitle("Acceso rápido")
            if (pb.id.isNotBlank() && pb.title.isNotBlank()) {
                quickRows.addItem(
                    Row.Builder()
                        .setTitle(if (pb.isPlaying) "Sonando: ${pb.title}" else "Retomar: ${pb.title}")
                        .addText(pb.artist.ifBlank { "SONA" })
                        .setImage(
                            coverCarIcon(carContext, pb.cover, "recent") { scheduleInvalidate() },
                            Row.IMAGE_TYPE_MEDIUM
                        )
                        .setOnClickListener { screenManager.push(SonaCarNowPlayingScreen(carContext)) }
                        .build()
                )
            }
            val latestProg = SonaBridgeBus.getLatestInProgressMaxi()
            if (latestProg != null) {
                quickRows.addItem(
                    Row.Builder()
                        .setTitle("Continuar MaxiFlaix · ${SonaBridgeBus.formatDurationMinSec(latestProg.second.positionSec)}")
                        .addText(latestProg.first.title)
                        .setImage(
                            coverCarIcon(carContext, latestProg.first.cover, "maxiflaix") { scheduleInvalidate() },
                            Row.IMAGE_TYPE_MEDIUM
                        )
                        .setOnClickListener { playAndOpenNowPlaying("maxiflaix", latestProg.first.id) }
                        .build()
                )
            }
            quickRows.addItem(
                Row.Builder()
                    .setTitle("Última sesión MaxiFlaix 1h")
                    .addText(lib.maxiflaix.firstOrNull()?.title ?: "Maratón de fin de semana")
                    .setImage(
                        coverCarIcon(carContext, SonaCatalog.nodeArtUri("maxi_latest"), "maxi_latest") { scheduleInvalidate() },
                        Row.IMAGE_TYPE_MEDIUM
                    )
                    .setOnClickListener { playAndOpenNowPlaying("maxiflaix", "__latest__") }
                    .build()
            )
            quickRows.addItem(
                Row.Builder()
                    .setTitle("MaxiFlaix aleatoria 1h")
                    .addText("Sesión sorpresa al instante")
                    .setImage(
                        coverCarIcon(carContext, SonaCatalog.nodeArtUri("maxi_random"), "maxi_random") { scheduleInvalidate() },
                        Row.IMAGE_TYPE_MEDIUM
                    )
                    .setOnClickListener { playAndOpenNowPlaying("maxiflaix", "__random__") }
                    .build()
            )
            builder.addSection(quickRows.build())
            sectionsAdded++
        }

        // Large artwork grid for Recent or Top Radios
        val gridSource = if (lib.recent.isNotEmpty()) lib.recent.take(12) else lib.radios.take(12)
        if (gridSource.isNotEmpty()) {
            val grid = GridSection.Builder()
                .setTitle(if (lib.recent.isNotEmpty()) "Escuchado recientemente" else "Emisoras destacadas")
                .setItemSize(GridSection.ITEM_SIZE_LARGE)
            gridSource.forEach { entry ->
                grid.addItem(
                    GridItem.Builder()
                        .setTitle(entry.title.ifBlank { "SONA" })
                        .setText(
                            if (entry.type == "maxiflaix") SonaBridgeBus.getMaxiStatusSubtitle(entry)
                            else entry.artist.ifBlank { "SONA" }
                        )
                        .setImage(
                            coverCarIcon(carContext, entry.cover, "recent") { scheduleInvalidate() },
                            GridItem.IMAGE_TYPE_LARGE
                        )
                        .setOnClickListener { playAndOpenNowPlaying(entry.kind, entry.id) }
                        .build()
                )
            }
            builder.addSection(grid.build())
            sectionsAdded++
        }

        // Synced playlists preview on Home if present
        if (lib.playlists.isNotEmpty()) {
            val plGrid = GridSection.Builder()
                .setTitle("Tus listas sincronizadas")
                .setItemSize(GridSection.ITEM_SIZE_MEDIUM)
            lib.playlists.take(8).forEach { pl ->
                plGrid.addItem(
                    GridItem.Builder()
                        .setTitle(pl.name)
                        .setText("${pl.tracks.size} temas")
                        .setImage(
                            coverCarIcon(carContext, pl.cover, "lists") { scheduleInvalidate() },
                            GridItem.IMAGE_TYPE_LARGE
                        )
                        .setOnClickListener { screenManager.push(SonaCarPlaylistScreen(carContext, pl)) }
                        .build()
                )
            }
            builder.addSection(plGrid.build())
            sectionsAdded++
        }

        if (sectionsAdded == 0) {
            builder.addSection(
                RowSection.Builder()
                    .setTitle("SONA")
                    .addItem(
                        Row.Builder()
                            .setTitle("Flaix FM · En directo")
                            .addText("Toca para empezar a escuchar")
                            .setOnClickListener { playAndOpenNowPlaying("radio", "es_flaix_fm") }
                            .build()
                    )
                    .build()
            )
        }

        attachApi8QuickActions(builder, isApi9)
        return builder.build()
    }

    private fun buildMaxiFlaixContent(lib: LibrarySnapshot, isApi9: Boolean): SectionedItemTemplate {
        val builder = SectionedItemTemplate.Builder()

        val heroRowsBuilder = RowSection.Builder()
            .setTitle("MaxiFlaix · Maratón 1h")

        SonaBridgeBus.getLatestInProgressMaxi()?.let { (ep, rec) ->
            heroRowsBuilder.addItem(
                Row.Builder()
                    .setTitle("Continuar donde lo dejaste · ${SonaBridgeBus.formatDurationMinSec(rec.positionSec)}")
                    .addText(ep.title)
                    .setImage(
                        coverCarIcon(carContext, ep.cover, "maxiflaix") { scheduleInvalidate() },
                        Row.IMAGE_TYPE_MEDIUM
                    )
                    .setOnClickListener { playAndOpenNowPlaying("maxiflaix", ep.id) }
                    .build()
            )
        }

        val heroRows = heroRowsBuilder
            .addItem(
                Row.Builder()
                    .setTitle("Última sesión disponible")
                    .addText(lib.maxiflaix.firstOrNull()?.title ?: "Recopilatorio semanal")
                    .setImage(
                        coverCarIcon(carContext, SonaCatalog.nodeArtUri("maxi_latest"), "maxi_latest") { scheduleInvalidate() },
                        Row.IMAGE_TYPE_MEDIUM
                    )
                    .setOnClickListener { playAndOpenNowPlaying("maxiflaix", "__latest__") }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle("Sesión aleatoria 1h")
                    .addText("Sorpresa · sin parar")
                    .setImage(
                        coverCarIcon(carContext, SonaCatalog.nodeArtUri("maxi_random"), "maxi_random") { scheduleInvalidate() },
                        Row.IMAGE_TYPE_MEDIUM
                    )
                    .setOnClickListener { playAndOpenNowPlaying("maxiflaix", "__random__") }
                    .build()
            )
            .build()
        builder.addSection(heroRows)

        if (lib.maxiflaix.isNotEmpty()) {
            val grid = GridSection.Builder()
                .setTitle("Sesiones recientes (${lib.maxiflaix.size})")
                .setItemSize(GridSection.ITEM_SIZE_LARGE)
            lib.maxiflaix.take(18).forEach { ep ->
                grid.addItem(
                    GridItem.Builder()
                        .setTitle(ep.title.ifBlank { "MaxiFlaix" })
                        .setText(SonaBridgeBus.getMaxiStatusSubtitle(ep))
                        .setImage(
                            coverCarIcon(carContext, ep.cover, "maxiflaix") { scheduleInvalidate() },
                            GridItem.IMAGE_TYPE_LARGE
                        )
                        .setOnClickListener { playAndOpenNowPlaying("maxiflaix", ep.id) }
                        .build()
                )
            }
            builder.addSection(grid.build())
        }

        attachApi8QuickActions(builder, isApi9)
        return builder.build()
    }

    private fun buildRadiosContent(lib: LibrarySnapshot, isApi9: Boolean): SectionedItemTemplate {
        val builder = SectionedItemTemplate.Builder()
        val esRadios = lib.radios.filter { it.type != "hifi" && !it.id.startsWith("rp_") && !it.id.startsWith("fip_") }
        val hifiRadios = lib.radios.filter { it.type == "hifi" || it.id.startsWith("rp_") || it.id.startsWith("fip_") }

        if (esRadios.isNotEmpty()) {
            val gridEs = GridSection.Builder()
                .setTitle("Radios España (${esRadios.size})")
                .setItemSize(GridSection.ITEM_SIZE_MEDIUM)
                .setItemImageShape(GridSection.ITEM_IMAGE_SHAPE_CIRCLE)
            esRadios.take(16).forEach { st ->
                gridEs.addItem(
                    GridItem.Builder()
                        .setTitle(st.title)
                        .setText(st.artist.ifBlank { "En directo" })
                        .setImage(
                            coverCarIcon(carContext, st.cover, "radios") { scheduleInvalidate() },
                            GridItem.IMAGE_TYPE_LARGE
                        )
                        .setOnClickListener { playAndOpenNowPlaying("radio", st.id) }
                        .build()
                )
            }
            builder.addSection(gridEs.build())
        }

        if (hifiRadios.isNotEmpty()) {
            val gridHiFi = GridSection.Builder()
                .setTitle("Hi-Fi Sin Anuncios (${hifiRadios.size})")
                .setItemSize(GridSection.ITEM_SIZE_MEDIUM)
                .setItemImageShape(GridSection.ITEM_IMAGE_SHAPE_CIRCLE)
            hifiRadios.take(10).forEach { st ->
                gridHiFi.addItem(
                    GridItem.Builder()
                        .setTitle(st.title)
                        .setText(st.artist.ifBlank { "320k Hi-Fi" })
                        .setImage(
                            coverCarIcon(carContext, st.cover, "radios") { scheduleInvalidate() },
                            GridItem.IMAGE_TYPE_LARGE
                        )
                        .setOnClickListener { playAndOpenNowPlaying("radio", st.id) }
                        .build()
                )
            }
            builder.addSection(gridHiFi.build())
        }

        attachApi8QuickActions(builder, isApi9)
        return builder.build()
    }

    private fun buildListsContent(lib: LibrarySnapshot, isApi9: Boolean): SectionedItemTemplate {
        val builder = SectionedItemTemplate.Builder()
        if (lib.playlists.isEmpty()) {
            builder.addSection(
                RowSection.Builder()
                    .setTitle("Mis Listas")
                    .addItem(
                        Row.Builder()
                            .setTitle("Sin listas sincronizadas todavía")
                            .addText("Inicia sesión con Google en SONA para ver aquí tus playlists")
                            .setImage(
                                coverCarIcon(carContext, SonaCatalog.nodeArtUri("lists"), "lists") { scheduleInvalidate() },
                                Row.IMAGE_TYPE_MEDIUM
                            )
                            .setOnClickListener { activeTabId = TAB_RADIOS; invalidate() }
                            .build()
                    )
                    .build()
            )
        } else {
            val grid = GridSection.Builder()
                .setTitle("Mis Listas (${lib.playlists.size})")
                .setItemSize(GridSection.ITEM_SIZE_LARGE)
            lib.playlists.take(16).forEach { pl ->
                grid.addItem(
                    GridItem.Builder()
                        .setTitle(pl.name)
                        .setText("${pl.tracks.size} canciones")
                        .setImage(
                            coverCarIcon(carContext, pl.cover, "lists") { scheduleInvalidate() },
                            GridItem.IMAGE_TYPE_LARGE
                        )
                        .setOnClickListener { screenManager.push(SonaCarPlaylistScreen(carContext, pl)) }
                        .build()
                )
            }
            builder.addSection(grid.build())
        }

        attachApi8QuickActions(builder, isApi9)
        return builder.build()
    }
}

/**
 * Car App Library MediaPlaybackTemplate screen with SONA custom Queue + Search header actions.
 */
class SonaCarNowPlayingScreen(carContext: CarContext) : Screen(carContext) {

    override fun onGetTemplate(): Template {
        val header = Header.Builder()
            .setStartHeaderAction(Action.BACK)
            .setTitle("SONA")
            .addEndHeaderAction(
                Action.Builder()
                    .setTitle("Cola")
                    .setIcon(tintedCarIcon(carContext, R.drawable.ic_car_queue))
                    .setOnClickListener { screenManager.push(SonaCarQueueScreen(carContext)) }
                    .build()
            )
            .addEndHeaderAction(
                Action.Builder()
                    .setIcon(tintedCarIcon(carContext, R.drawable.ic_car_search))
                    .setOnClickListener { screenManager.push(SonaCarSearchScreen(carContext)) }
                    .build()
            )
            .build()

        val builder = MediaPlaybackTemplate.Builder()
            .setHeader(header)

        if (carContext.carAppApiLevel >= 9) {
            builder.setStyle(
                MediaPlaybackStyle.Builder()
                    .setProgressBarStrokeCap(StrokeCap.ROUND)
                    .build()
            )
        }
        return builder.build()
    }
}

/**
 * Playlist detail screen showing synced playlist tracks with real artwork thumbnails.
 */
class SonaCarPlaylistScreen(
    carContext: CarContext,
    private val playlist: PlaylistEntry
) : Screen(carContext) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var refreshScheduled = false

    private fun scheduleInvalidate() {
        if (refreshScheduled) return
        refreshScheduled = true
        mainHandler.postDelayed({
            refreshScheduled = false
            try { invalidate() } catch (_: Exception) {}
        }, 120L)
    }

    override fun onGetTemplate(): Template {
        val header = Header.Builder()
            .setStartHeaderAction(Action.BACK)
            .setTitle(playlist.name)
            .addEndHeaderAction(
                Action.Builder()
                    .setTitle("Reproductor")
                    .setIcon(tintedCarIcon(carContext, R.drawable.ic_car_queue))
                    .setOnClickListener { screenManager.push(SonaCarNowPlayingScreen(carContext)) }
                    .build()
            )
            .build()

        val rows = RowSection.Builder()
            .setTitle("${playlist.tracks.size} canciones")

        if (playlist.tracks.isEmpty()) {
            rows.addItem(
                Row.Builder()
                    .setTitle("Esta lista está vacía")
                    .addText("Añade canciones desde SONA")
                    .build()
            )
        } else {
            playlist.tracks.take(24).forEach { track ->
                rows.addItem(
                    Row.Builder()
                        .setTitle(track.title.ifBlank { "Canción" })
                        .addText(track.artist.ifBlank { playlist.name })
                        .setImage(
                            coverCarIcon(carContext, track.cover, "lists") { scheduleInvalidate() },
                            Row.IMAGE_TYPE_MEDIUM
                        )
                        .setOnClickListener {
                            SonaBridgeBus.playFromCar(carContext.applicationContext, "pltrack", track.id)
                            screenManager.push(SonaCarNowPlayingScreen(carContext))
                        }
                        .build()
                )
            }
        }

        return SectionedItemTemplate.Builder()
            .setHeader(header)
            .addSection(rows.build())
            .build()
    }
}

/**
 * Live queue screen opened directly from the MediaPlaybackTemplate header.
 */
class SonaCarQueueScreen(carContext: CarContext) : Screen(carContext) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var refreshScheduled = false

    private fun scheduleInvalidate() {
        if (refreshScheduled) return
        refreshScheduled = true
        mainHandler.postDelayed({
            refreshScheduled = false
            try { invalidate() } catch (_: Exception) {}
        }, 120L)
    }

    override fun onGetTemplate(): Template {
        val header = Header.Builder()
            .setStartHeaderAction(Action.BACK)
            .setTitle("Cola de reproducción")
            .build()

        val queue = SonaBridgeBus.getActiveCarQueue()
        val currentId = SonaBridgeBus.playback.id
        val rows = RowSection.Builder()
            .setTitle(if (queue.isNotEmpty()) "A continuación (${queue.size})" else "Cola")

        if (queue.isEmpty()) {
            rows.addItem(
                Row.Builder()
                    .setTitle("Sin cola activa")
                    .addText("Elige una radio, sesión MaxiFlaix o playlist")
                    .build()
            )
        } else {
            queue.take(20).forEach { entry ->
                val isCurrent = entry.id == currentId
                rows.addItem(
                    Row.Builder()
                        .setTitle(if (isCurrent) "▶ ${entry.title}" else entry.title)
                        .addText(entry.artist.ifBlank { "SONA" })
                        .setImage(
                            coverCarIcon(carContext, entry.cover, "recent") { scheduleInvalidate() },
                            Row.IMAGE_TYPE_MEDIUM
                        )
                        .setOnClickListener {
                            SonaBridgeBus.playFromCar(carContext.applicationContext, entry.kind, entry.id)
                            screenManager.pop()
                        }
                        .build()
                )
            }
        }

        return SectionedItemTemplate.Builder()
            .setHeader(header)
            .addSection(rows.build())
            .build()
    }
}

/**
 * Native in-car SearchTemplate searching Radios, MaxiFlaix sessions, Recent items, and all synced playlists.
 */
class SonaCarSearchScreen(carContext: CarContext) : Screen(carContext) {

    private var query: String = ""

    override fun onGetTemplate(): Template {
        val lib = SonaBridgeBus.library
        val q = query.trim().lowercase()

        val matches = mutableListOf<MediaEntry>()
        if (q.isEmpty()) {
            matches.addAll(lib.recent.take(4))
            matches.addAll(lib.radios.take(6))
        } else {
            fun addMatching(list: List<MediaEntry>) {
                for (it in list) {
                    if (matches.size >= 14) break
                    if (it.title.lowercase().contains(q) || it.artist.lowercase().contains(q)) {
                        if (matches.none { m -> m.kind == it.kind && m.id == it.id }) {
                            matches.add(it)
                        }
                    }
                }
            }
            addMatching(lib.radios)
            addMatching(lib.maxiflaix)
            addMatching(lib.recent)
            for (pl in lib.playlists) {
                addMatching(pl.tracks)
            }
        }

        val listBuilder = ItemList.Builder()
            .setNoItemsMessage(if (q.isEmpty()) "Escribe para buscar radios, MaxiFlaix o tus listas" else "Sin resultados para \"$query\"")

        matches.take(12).forEach { entry ->
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(entry.title.ifBlank { "SONA" })
                    .addText(entry.artist.ifBlank { entry.kind })
                    .setOnClickListener {
                        SonaBridgeBus.playFromCar(carContext.applicationContext, entry.kind, entry.id)
                        screenManager.push(SonaCarNowPlayingScreen(carContext))
                    }
                    .build()
            )
        }

        return SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) {
                query = searchText
                invalidate()
            }

            override fun onSearchSubmitted(searchText: String) {
                query = searchText
                invalidate()
            }
        })
            .setHeaderAction(Action.BACK)
            .setInitialSearchText(query)
            .setSearchHint("Radio, MaxiFlaix o canción de tus listas...")
            .setShowKeyboardByDefault(true)
            .setItemList(listBuilder.build())
            .build()
    }
}
