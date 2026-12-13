package com.github.avbox.osc.ui

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.avbox.osc.R
import com.github.avbox.osc.api.ApiConfig
import com.github.avbox.osc.event.UiChange
import com.github.avbox.osc.event.UiEvents
import com.github.avbox.osc.bean.AbsXml
import com.github.avbox.osc.bean.Movie
import com.github.avbox.osc.bean.VodInfo
import com.github.avbox.osc.data.AppGraph
import com.github.avbox.osc.download.OfflineStore
import com.github.avbox.osc.data.EpisodeTotals
import com.github.avbox.osc.data.HistoryWriter
import com.github.avbox.osc.data.VodFollow
import com.github.avbox.osc.net.SearchHelper
import com.github.avbox.osc.player.PlaybackService
import com.github.avbox.osc.player.PlaybackSession
import com.github.avbox.osc.sourcedata.SourceViewModel
import com.github.avbox.osc.util.AppContextHolder
import com.github.avbox.osc.api.TmdbApi
import com.github.avbox.osc.api.TmdbPoster
import com.github.avbox.osc.bean.TmdbDetail
import com.github.avbox.osc.bean.TmdbEpisode
import com.github.avbox.osc.bean.TmdbPerson
import com.github.avbox.osc.bean.TmdbPosterCache
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys
import com.github.avbox.osc.util.TmdbImages
import com.github.avbox.osc.util.HistoryHelper
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.LanguageManager
import com.github.avbox.osc.sourcedata.Thunder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.github.avbox.osc.ui.components.toVodInfo

class DetailViewModel : ViewModel(), TmdbPosterCache {

    val tmdbPosterStyleCode: StateFlow<Int> = TmdbImages.configEpoch
        .map { KV.get(KVKeys.TMDB_POSTER_STYLE, 0) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, KV.get(KVKeys.TMDB_POSTER_STYLE, 0))

    override fun tmdbCachedPoster(name: String?, year: Int, altName: String?): String? =
        TmdbPoster.cachedPoster(name, year, altName)

    private fun str(resId: Int, vararg args: Any): String {
        val context = AppContextHolder.context() ?: return ""
        return LanguageManager.localized(context).getString(resId, *args)
    }

    sealed interface PageState {
        data object Loading : PageState
        data class Empty(val msg: String? = null) : PageState
        data object Ready : PageState
    }

    data class SourceChip(val key: String, val name: String)

    private val _pageState = MutableStateFlow<PageState>(PageState.Loading)
    val pageState = _pageState.asStateFlow()

    data class VodUiSnapshot(val rev: Int, val info: VodInfo)

    private val _vodUi = MutableStateFlow<VodUiSnapshot?>(null)
    val vodUi: StateFlow<VodUiSnapshot?> = _vodUi.asStateFlow()
    private val _fullScreen = MutableStateFlow(false)
    val fullScreen = _fullScreen.asStateFlow()
    // A2 播放模式：Detail=未播/海报态，Inline=内嵌小窗起播，Fullscreen=全屏。
    // 点播放进 Inline（内嵌承载），手机横屏自动升 Fullscreen；退出全屏回 Inline。
    private val _playMode = MutableStateFlow(DetailPlayMode.Detail)
    val playMode = _playMode.asStateFlow()
    private var fullscreenOrigin = DetailPlayMode.Detail
    /** 供 Activity 判断全屏来源是否内嵌（返回时内嵌来源继续播不停播） */
    fun fullscreenOriginIsInline(): Boolean = fullscreenOrigin == DetailPlayMode.Inline
    // A2：内嵌态只在第一次横屏时自动升全屏，之后手机横放不再自动切（防操作乱跳）
    private var hasAutoPromoted = false
    private val _rotating = MutableStateFlow(false)
    val rotating: StateFlow<Boolean> = _rotating.asStateFlow()
    private val _enteringFullscreen = MutableStateFlow(false)
    val enteringFullscreen = _enteringFullscreen.asStateFlow()
    private val _exitingFullscreen = MutableStateFlow(false)
    val exitingFullscreen = _exitingFullscreen.asStateFlow()
    private val _playSignal = MutableStateFlow(0)
    val playSignal = _playSignal.asStateFlow()
    private val _collected = MutableStateFlow(false)
    val collected = _collected.asStateFlow()
    private val _follow = MutableStateFlow<VodFollow?>(null)
    val follow = _follow.asStateFlow()

    private val _tmdbDetail = MutableStateFlow<TmdbDetail?>(null)
    val tmdbDetail = _tmdbDetail.asStateFlow()
    private val _tmdbLogoPath = MutableStateFlow<String?>(null)
    val tmdbLogoPath = _tmdbLogoPath.asStateFlow()
    private val _tmdbEpisodeMeta = MutableStateFlow<List<TmdbEpisode>?>(null)
    val tmdbEpisodeMeta = _tmdbEpisodeMeta.asStateFlow()
    private val _tmdbHeroImages = MutableStateFlow<TmdbImagesState?>(null)
    val tmdbHeroImages = _tmdbHeroImages.asStateFlow()
    private val _tmdbHeroBackdrops = MutableStateFlow<TmdbImagesState?>(null)
    val tmdbHeroBackdrops = _tmdbHeroBackdrops.asStateFlow()
    private val _tmdbPerson = MutableStateFlow<TmdbPersonState?>(null)
    val tmdbPerson = _tmdbPerson.asStateFlow()
    private val _tmdbPosterPath = MutableStateFlow<TmdbPosterPathState?>(null)
    val tmdbPosterPath = _tmdbPosterPath.asStateFlow()

    fun seasonHintFor(name: String?, flag: String?): Int? =
        TmdbApi.parseSeasonHint(name) ?: TmdbApi.parseSeasonHint(flag)

    fun ensureTmdbDetail(name: String?, altName: String?, year: Int) {
        if (name.isNullOrBlank()) {
            _tmdbDetail.value = null
            tmdbDetailKey = null
            return
        }
        val epoch = TmdbImages.configEpoch.value
        val key = listOf(name, altName, year, epoch)
        if (tmdbDetailKey == key) return
        tmdbDetailKey = key
        val cached = TmdbPoster.cachedDetail(name, year, altName)
        _tmdbDetail.value = cached
        if (cached == null) {
            viewModelScope.launch {
                val resolved = TmdbPoster.resolveDetail(name, year, altName)
                if (tmdbDetailKey == key) _tmdbDetail.value = resolved
            }
        }
    }

    fun ensureTmdbLogo(title: String?, altTitle: String?, year: Int) {
        if (title.isNullOrBlank()) {
            _tmdbLogoPath.value = null
            tmdbLogoKey = null
            return
        }
        val epoch = TmdbImages.configEpoch.value
        val key = listOf(title, altTitle, year, epoch)
        if (tmdbLogoKey == key) return
        tmdbLogoKey = key
        val cached = TmdbPoster.cachedLogo(title, year, altTitle)
        _tmdbLogoPath.value = cached
        if (cached == null) {
            viewModelScope.launch {
                val resolved = TmdbPoster.resolveLogo(title, year, altTitle)
                if (tmdbLogoKey == key) _tmdbLogoPath.value = resolved
            }
        }
    }

    fun ensureTmdbEpisodeMeta(
        name: String?,
        altName: String?,
        year: Int,
        episodeCount: Int,
        seasonHint: Int?,
        sourceOrder: List<Int>,
    ) {
        if (name.isNullOrBlank() || episodeCount <= 0) {
            _tmdbEpisodeMeta.value = null
            tmdbEpisodeMetaKey = null
            return
        }
        val epoch = TmdbImages.configEpoch.value
        val key = listOf(name, altName, year, episodeCount, seasonHint, sourceOrder, epoch)
        if (tmdbEpisodeMetaKey == key) return
        tmdbEpisodeMetaKey = key
        val cached = TmdbPoster.cachedEpisodeMeta(name, episodeCount, seasonHint, sourceOrder, altName)
        _tmdbEpisodeMeta.value = cached
        if (cached == null) {
            viewModelScope.launch {
                val resolved = TmdbPoster.resolveEpisodeMeta(
                    name, year, episodeCount, seasonHint, sourceOrder, altName,
                )
                if (tmdbEpisodeMetaKey == key) _tmdbEpisodeMeta.value = resolved
            }
        }
    }

    fun ensureTmdbHeroImages(title: String?, altTitle: String?, year: Int) {
        ensureTmdbImages(
            title, altTitle, year, _tmdbHeroImages,
            cached = { name, y, alt -> TmdbPoster.cachedImages(name, y, alt) },
            resolve = { name, y, alt -> TmdbPoster.resolveImages(name, y, alt) },
        )
    }

    fun ensureTmdbHeroBackdrops(title: String?, altTitle: String?, year: Int) {
        ensureTmdbImages(
            title, altTitle, year, _tmdbHeroBackdrops,
            cached = { name, y, alt -> TmdbPoster.cachedBackdrops(name, y, alt) },
            resolve = { name, y, alt -> TmdbPoster.resolveBackdrops(name, y, alt) },
        )
    }

    private fun ensureTmdbImages(
        title: String?,
        altTitle: String?,
        year: Int,
        target: MutableStateFlow<TmdbImagesState?>,
        cached: (String, Int, String?) -> List<String>?,
        resolve: suspend (String, Int, String?) -> List<String>,
    ) {
        if (title.isNullOrBlank()) {
            target.value = null
            return
        }
        val key = listOf(title, altTitle, year, TmdbImages.configEpoch.value)
        if (target.value?.key == key) return
        val cachedPaths = cached(title, year, altTitle)
        target.value = TmdbImagesState(key, cachedPaths)
        if (cachedPaths == null) {
            viewModelScope.launch {
                val resolved = resolve(title, year, altTitle)
                if (target.value?.key == key) target.value = TmdbImagesState(key, resolved)
            }
        }
    }

    fun ensureTmdbPerson(id: Int) {
        if (id <= 0) {
            _tmdbPerson.value = null
            return
        }
        val epoch = TmdbImages.configEpoch.value
        val existing = _tmdbPerson.value
        if (existing?.id == id && existing.epoch == epoch) return
        val cached = TmdbPoster.cachedPerson(id)
        _tmdbPerson.value = TmdbPersonState(id, epoch, cached, cached == null)
        if (cached == null) {
            viewModelScope.launch {
                val resolved = TmdbPoster.resolvePerson(id)
                val current = _tmdbPerson.value
                if (current?.id == id && current.epoch == epoch) {
                    _tmdbPerson.value = TmdbPersonState(id, epoch, resolved, false)
                }
            }
        }
    }

    data class TmdbImagesState(val key: List<Any?>, val paths: List<String>?)

    data class TmdbPersonState(val id: Int, val epoch: Int, val person: TmdbPerson?, val loading: Boolean)

    data class TmdbPosterPathState(val key: List<Any?>, val path: String?)

    fun ensureTmdbPosterPath(title: String?, altTitle: String?, year: Int) {
        val key = listOf(title, altTitle, year, TmdbImages.configEpoch.value)
        if (title.isNullOrBlank() || !TmdbImages.isActive()) {
            _tmdbPosterPath.value = TmdbPosterPathState(key, "")
            return
        }
        if (_tmdbPosterPath.value?.key == key) return
        val cached = TmdbPoster.cachedPoster(title, year, altTitle) ?: ""
        _tmdbPosterPath.value = TmdbPosterPathState(key, cached)
        if (cached.isEmpty()) {
            viewModelScope.launch {
                val resolved = TmdbPoster.resolvePoster(title, year, altTitle) ?: ""
                if (_tmdbPosterPath.value?.key == key) {
                    _tmdbPosterPath.value = TmdbPosterPathState(key, resolved)
                }
            }
        }
    }

    private var tmdbDetailKey: List<Any?>? = null
    private var tmdbLogoKey: List<Any?>? = null
    private var tmdbEpisodeMetaKey: List<Any?>? = null
    private val _qualityOptions = MutableStateFlow<List<String>>(emptyList())
    val qualityOptions = _qualityOptions.asStateFlow()
    private val _qualitySelected = MutableStateFlow(0)
    val qualitySelected = _qualitySelected.asStateFlow()
    private val _sourceChips = MutableStateFlow<List<SourceChip>>(emptyList())
    val sourceChips = _sourceChips.asStateFlow()
    private val _sourcesSearching = MutableStateFlow(false)
    val sourcesSearching = _sourcesSearching.asStateFlow()
    private val _episodeSheet = MutableStateFlow(false)
    val episodeSheet = _episodeSheet.asStateFlow()
    private val _toastEvent = MutableSharedFlow<String>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val toastEvent: SharedFlow<String> = _toastEvent.asSharedFlow()

    private val _finishEvent = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val finishEvent: SharedFlow<Unit> = _finishEvent.asSharedFlow()

    private val playbackCommandChannel = Channel<PlaybackCommand>(Channel.BUFFERED)
    val playbackCommands: Flow<PlaybackCommand> = playbackCommandChannel.receiveAsFlow()

    var vodInfo: VodInfo? = null; private set
    var vodId = ""; private set
    var sourceKey = ""; private set
    var firstsourceKey = ""; private set

    private var manualLineSwitchPending = false

    private var manualLineSwitchTargetIndex = -1

    private var vodName = ""
    private var vodPicture = ""
    private var fromCollect = false

    val pendingPicture: String get() = vodPicture

    private val sourceViewModel = SourceViewModel()
    private val navStack = DetailNavStack()
    private var searchJob: Job? = null
    private var detailBuildToken = 0

    private var detailRequestToken = 0

    private var detailRetryTarget: String? = null
    private var detailRetryJob: Job? = null

    private val fallbackCandidates = ArrayList<Movie.Video>()
    private val candidateKeys = HashSet<String>()
    private val triedKeys = HashSet<String>()
    private val usedSourceKeys = HashSet<String>()
    // 详情页多源搜索并发：跟随设置「搜索线程」（下限 16，保证 31 个源基本一批跑完）。
    // 原先固定 16 不跟设置，用户调搜索线程对详情页无效。
    // 详情页源搜索信号量：每次搜索前按当前设置重建（设置改完立即生效，
    // 不需要重建 ViewModel）。对齐 SearchViewModel 的做法。
    private var detailSemaphorePermits = detailSearchConcurrency()
    @Volatile
    private var semaphore = Semaphore(detailSemaphorePermits)
    private val pendingSearchDone = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val searchCaller = SourceViewModel()
    private var fallbackKeepCurrentDetail = false
    private var fallbackLoadingCandidate = false
    private var fallbackActive = false
    private var fallbackAutoSwitch = false
    private var fallbackEpisode: VodInfo.VodSeries? = null
    private var fallbackEpisodeIndex = -1
    private var detailTimeoutScheduled = false
    private var detailTimeoutJob: Job? = null

    private class SwitchSnapshot(
        val vodInfo: VodInfo,
        val vodId: String,
        val sourceKey: String,
        val firstsourceKey: String,
        val vodName: String,
        val vodPicture: String,
        val wasPlaying: Boolean,
    )

    private var switchSnapshot: SwitchSnapshot? = null

    private var searchToken = 0
    private var searchTitle = ""

    init {
        viewModelScope.launch {
            sourceViewModel.detailResult.flow.collect { data ->
                if (DetailResponseGuard.isCurrent(detailRequestToken, data?.detailToken)) onDetailResult(data)
            }
        }
        viewModelScope.launch {
            searchCaller.searchResult.flow.collect {
                com.github.avbox.osc.util.DiagLog.i(
                    "SRC",
                    "collected token=${it?.searchToken} key=${it?.sourceKey} videos=${it?.movie?.videoList?.size ?: 0}",
                )
                onSearchResult(it)
            }
        }
        observeUiEvents()
        observeEngineState()
    }

    private var engineStateJob: Job? = null

    private fun observeEngineState() {
        if (engineStateJob?.isActive == true) return
        engineStateJob = viewModelScope.launch {
            while (isActive) {
                val engine = PlaybackService.peek()
                val controller = engine?.controller()
                if (engine == null || controller == null) {
                    delay(250)
                    continue
                }
                val subscriptions = launch {
                    launch {
                        controller.selection.collect {
                            val playing = controller.vod() ?: return@collect
                            syncPlayingVodInfo(playing)
                        }
                    }
                    launch {
                        controller.quality.collect { result ->
                            val playing = controller.vod() ?: return@collect
                            val info = vodInfo ?: return@collect
                            if (playing.id != info.id || playing.sourceKey != info.sourceKey) return@collect
                            updateQualityOptions(result)
                        }
                    }
                    launch {
                        controller.persistedPlayerCfg.collect { cfg ->
                            val playing = controller.vod() ?: return@collect
                            val info = vodInfo ?: return@collect
                            if (playing.id != info.id || playing.sourceKey != info.sourceKey) return@collect
                            if (cfg != null && info.playerCfg != cfg) {
                                commitVodInfo(info.copy(playerCfg = cfg))
                                insertVod()
                            }
                        }
                    }
                }
                while (isActive && PlaybackService.peek() === engine) delay(500)
                subscriptions.cancel()
            }
        }
    }

    fun initFromIntent(intent: Intent?) {
        if (vodId.isNotEmpty()) return
        val target = parseTarget(intent) ?: return
        navStack.push(target)
        applyTarget(target)
    }

    fun pushTargetFromIntent(intent: Intent?) {
        val target = parseTarget(intent) ?: return
        if (!navStack.push(target)) return
        applyTarget(target)
    }

    fun backToPreviousTarget(): Boolean {
        val previous = navStack.pop() ?: return false
        applyTarget(previous)
        return true
    }

    private var pendingAutoPlay = false
    /** 区分本次 autoPlay 是换源续播(true) 还是首次外部跳进详情(false) */
    private var autoPlayFromSourceSwitch = false

    /** AI 生成的一句话看点，供详情页展示。 */
    private val _aiSummary = MutableStateFlow<String?>(null)
    val aiSummary = _aiSummary.asStateFlow()

    private fun loadAiSummary(info: VodInfo) {
        if (!com.github.avbox.osc.ai.AiClient.isReady()) return
        if (!com.github.avbox.osc.ai.AiFeatures.summaryEnabled()) return
        viewModelScope.launch(Dispatchers.IO) {
            val text = runCatching {
                com.github.avbox.osc.ai.AiFeatures.summarize(
                    info.name, info.year, info.type, info.des,
                )
            }.getOrNull()
            // 防思考链污染：含明显思考过程标记/超长（看点应≤60字）的一律丢弃，保留原简介
            val clean = text?.takeIf {
                it.length <= 120 &&
                    !it.contains("Thinking Process", ignoreCase = true) &&
                    !it.contains("Analyze the Request", ignoreCase = true) &&
                    !it.contains("Constraint", ignoreCase = true) &&
                    !it.contains("**") &&
                    !it.contains("1. ") &&
                    !it.contains("* ")
            }
            if (!clean.isNullOrBlank()) {
                withContext(Dispatchers.Main) { _aiSummary.value = clean }
            }
        }
    }

    private fun parseTarget(intent: Intent?): DetailNavStack.Target? {
        val bundle = intent?.extras ?: return null
        pendingAutoPlay = bundle.getBoolean("taobox.autoPlay", false)
        autoPlayFromSourceSwitch = false
        return DetailNavStack.Target(
            vodId = bundle.getString("id", "").orEmpty(),
            sourceKey = bundle.getString("sourceKey", "").orEmpty(),
            title = bundle.getString("title", "").orEmpty(),
            picture = bundle.getString("picture", "").orEmpty(),
            fromCollect = bundle.getBoolean("collect", false),
        )
    }

    private fun applyTarget(target: DetailNavStack.Target) {
        cancelInFlightContent()
        resetContentState()
        resetPlayMode()
        sendCommand(PlaybackCommand.StopForContentSwitch)
        sendCommand(PlaybackCommand.SetEpisodeSheetOpen(false))
        fromCollect = target.fromCollect
        vodName = target.title
        vodPicture = target.picture
        loadDetail(target.vodId, target.sourceKey)
        AppLog.i("echo-detail-open collect=$fromCollect key=$sourceKey id=$vodId")
        if (vodName.isNotEmpty()) startSourceSearch()
    }

    private fun cancelInFlightContent() {
        searchJob?.cancel()
        searchJob = null
        pendingSearchDone.values.forEach { it.complete(Unit) }
        pendingSearchDone.clear()
        cancelDetailTimeout()
        searchToken = SEARCH_SEQ.incrementAndGet()
    }

    private fun resetContentState() {
        publishVodInfo(null)
        switchSnapshot = null
        firstsourceKey = ""
        searchTitle = ""
        manualLineSwitchPending = false
        _collected.value = false
        _follow.value = null
        _sourcesSearching.value = false
        _qualityOptions.value = emptyList()
        _qualitySelected.value = 0
        _episodeSheet.value = false
        _pageState.value = PageState.Loading
        fallbackEpisode = null
        fallbackEpisodeIndex = -1
        usedSourceKeys.clear()
        detailRetryTarget = null
        resetEngineState(keepChips = false)
    }

    fun onFullScreenToggleRequested(requested: Boolean, facts: DetailPlaybackFacts) {
        if (requested) {
            val reason = DetailFullScreenGate.refusalReason(
                _pageState.value,
                loadingText = { str(R.string.detail_content_not_ready) },
                emptyText = { str(R.string.detail_empty_source) },
            )
            if (reason != null) {
                _toastEvent.tryEmit(reason)
                return
            }
            fullscreenOrigin = _playMode.value
            enterFullscreen()
            return
        }
        // A2：退出全屏按来源回内嵌或海报态
        exitFullscreenToOrigin(facts)
    }

    fun settleRotation() {
        if (!_rotating.value) return
        _rotating.value = false
    }

    fun bumpRevision() {
        _vodUi.update { it?.copy(rev = it.rev + 1) }
    }

    private fun commitVodInfo(info: VodInfo) {
        vodInfo = info
        _vodUi.update { it?.copy(info = info, rev = it.rev + 1) }
    }

    private fun publishVodInfo(info: VodInfo?) {
        vodInfo = info
        _vodUi.value = info?.let { VodUiSnapshot(0, it) }
    }

    internal fun onPlayRequested(entry: DetailPlaybackEntry) {
        val list = vodInfo?.seriesMap?.get(vodInfo?.playFlag)
        if (list.isNullOrEmpty()) {
            _toastEvent.tryEmit(str(R.string.detail_no_playable_content))
            return
        }
        applyPlaybackEntry(entry)
    }

    internal fun applyPlaybackEntry(entry: DetailPlaybackEntry, resumable: Boolean = false) {
        val plan = DetailPlaybackPolicy.plan(entry, resumable)
        // A2：PlayCapsule/Episode 起播时，若用户选"内嵌小窗"则进 Inline 不直接全屏；
        // 横屏由 DetailActivity 监听 orientation 自动升 Fullscreen。其余入口按原策略。
        val preferInline = (entry == DetailPlaybackEntry.PlayCapsule || entry == DetailPlaybackEntry.Episode) &&
            !KV.get(KVKeys.DETAIL_PLAY_FULLSCREEN, true)
        if (preferInline && plan.startPlayback) {
            _playMode.value = DetailPlayMode.Inline
            com.github.avbox.osc.util.DiagLog.i("PLAY", "applyEntry=$entry -> Inline start=${plan.startPlayback}")
            _playSignal.value += 1
            return
        }
        com.github.avbox.osc.util.DiagLog.i("PLAY", "applyEntry=$entry enterFull=${plan.enterFullScreen} start=${plan.startPlayback}")
        if (plan.enterFullScreen) enterFullscreen()
        if (plan.startPlayback) _playSignal.value += 1
    }

    /** A2：内嵌态下手机横屏 → 仅第一次自动升全屏（之后横放不再自动切，防操作乱跳） */
    fun promoteInlineToFullscreen() {
        if (_playMode.value != DetailPlayMode.Inline) return
        if (hasAutoPromoted) return
        hasAutoPromoted = true
        fullscreenOrigin = DetailPlayMode.Inline
        _playMode.value = DetailPlayMode.Fullscreen
        enterFullscreen()
        com.github.avbox.osc.util.DiagLog.i("PLAY", "inline -> fullscreen (first landscape)")
    }

    /** A2：退出全屏。若来源是 Inline 则回内嵌态，否则回 Detail 海报态。 */
    fun exitFullscreenToOrigin(facts: DetailPlaybackFacts) {
        if (fullscreenOrigin == DetailPlayMode.Inline) {
            _fullScreen.value = false
            _enteringFullscreen.value = false
            _exitingFullscreen.value = false
            _rotating.value = DetailPlaybackCommands.exitFullScreenState(facts).second
            _playMode.value = DetailPlayMode.Inline
            Thunder.cancelPendingParse()
            com.github.avbox.osc.util.DiagLog.i("PLAY", "fullscreen -> inline (exit)")
            return
        }
        val next = DetailFullScreenSlide.exit(slideState()) ?: return
        applySlideState(next)
        Thunder.cancelPendingParse()
        _rotating.value = DetailPlaybackCommands.exitFullScreenState(facts).second
        _playMode.value = DetailPlayMode.Detail
    }

    /** A2：收起内嵌播放回海报态（停止内嵌承载，不停引擎——由调用方决定） */
    fun collapseInline() {
        if (_playMode.value != DetailPlayMode.Inline) return
        _playMode.value = DetailPlayMode.Detail
        fullscreenOrigin = DetailPlayMode.Detail
        com.github.avbox.osc.util.DiagLog.i("PLAY", "inline -> detail (collapse)")
    }

    fun resetPlayMode() {
        _playMode.value = DetailPlayMode.Detail
        fullscreenOrigin = DetailPlayMode.Detail
        hasAutoPromoted = false
    }

    private fun enterFullscreen() {
        val next = DetailFullScreenSlide.enter(slideState()) ?: return
        applySlideState(next)
        _playMode.value = DetailPlayMode.Fullscreen
    }

    fun onEntrySlideFinished() {
        val next = DetailFullScreenSlide.entryFinished(slideState()) ?: return
        applySlideState(next)
    }

    fun onExitSlideFinished() {
        applySlideState(DetailFullScreenSlide.exitFinished(slideState()))
    }

    fun cancelEntrySlide() {
        val next = DetailFullScreenSlide.cancelEntry(slideState()) ?: return
        applySlideState(next)
    }

    private fun slideState() = DetailFullScreenSlideState(
        fullScreen = _fullScreen.value,
        entering = _enteringFullscreen.value,
        exiting = _exitingFullscreen.value,
    )

    private fun applySlideState(state: DetailFullScreenSlideState) {
        _fullScreen.value = state.fullScreen
        _enteringFullscreen.value = state.entering
        _exitingFullscreen.value = state.exiting
    }

    private fun consumeManualLineSwitch(): Boolean {
        val pending = manualLineSwitchPending
        manualLineSwitchPending = false
        return pending
    }

    fun showEpisodeSheet() {
        _episodeSheet.value = true
        sendCommand(PlaybackCommand.SetEpisodeSheetOpen(true))
    }

    fun dismissEpisodeSheet() {
        _episodeSheet.value = false
        sendCommand(PlaybackCommand.SetEpisodeSheetOpen(false))
    }

    private fun retryDetailOnce(reason: String): Boolean {
        val key = sourceKey
        val id = vodId
        if (id.isEmpty()) return false
        val target = key + "|" + id
        if (detailRetryTarget == target) return false
        detailRetryTarget = target
        AppLog.i("echo-detail-retry key=$key id=$id reason=$reason")
        detailRetryJob?.cancel()
        detailRetryJob = viewModelScope.launch {
            delay(DETAIL_RETRY_DELAY_MS)
            if (sourceKey == key && vodId == id) loadDetail(id, key, force = true)
        }
        return true
    }

    private fun loadDetail(vid: String, key: String, force: Boolean = false) {
        val requestToken = nextDetailRequestToken()
        vodId = vid.orEmpty()
        sourceKey = key.orEmpty()
        firstsourceKey = sourceKey
        usedSourceKeys.add(firstsourceKey)
        refreshCollectState(sourceKey, vodId)
        if (DetailResponseGuard.isUnloadableTarget(vodId, ApiConfig.get().getSource(sourceKey) == null)) {
            onDetailUnavailable()
            return
        }
        // 上游同款：强制刷新先失效缓存，retry 不再命中旧坏缓存
        if (force) sourceViewModel.invalidateDetail(sourceKey, vodId)
        _pageState.value = PageState.Loading
        sourceViewModel.getDetail(sourceKey, vodId, false, requestToken)
    }

    private fun nextDetailRequestToken(): Int = ++detailRequestToken

    private fun refreshCollectState(key: String, vid: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val isCollected = try {
                AppGraph.collectRepository.isVodCollect(key, vid)
            } catch (th: Throwable) {
                AppLog.e("DetailViewModel", "collect state read failed: " + th, th)
                return@launch
            }
            val followRecord = try {
                AppGraph.followRepository.find(key, vid)
            } catch (th: Throwable) {
                AppLog.e("DetailViewModel", "follow state read failed: " + th, th)
                return@launch
            }
            withContext(Dispatchers.Main) {
                if (sourceKey != key || vodId != vid) return@withContext
                _collected.value = isCollected
                _follow.value = followRecord
            }
        }
    }

    fun retry() {
        if (vodId.isEmpty()) return
        detailRetryTarget = null
        loadDetail(vodId, sourceKey, force = true)
        if (searchTitle.isNotEmpty() && !_sourcesSearching.value) startSourceSearch()
    }

    private fun onDetailUnavailable() {
        if (fallbackActive) {
            fallbackLoadingCandidate = false
            loadNextFallbackCandidate()
            return
        }
        if (vodName.isNotEmpty() && !_sourcesSearching.value) startSourceSearch()
        val staleSource = ApiConfig.get().getSource(sourceKey) == null
        if (!(staleSource && startFallbackIfNeeded(auto = true))) {
            if (!rollbackManualSwitch()) enterEmpty()
        }
    }

    fun onDetailResult(absXml: AbsXml?) {
        if (fallbackActive && !fallbackLoadingCandidate) return
        if (absXml != null && !absXml.sourceKey.isNullOrEmpty() && absXml.sourceKey != sourceKey) return
        val videoList = absXml?.movie?.videoList
        val detailToken = ++detailBuildToken
        if (videoList != null && videoList.isNotEmpty()) {
            val wasFallback = fallbackLoadingCandidate
            if (fallbackLoadingCandidate) {
                fallbackLoadingCandidate = false
                cancelDetailTimeout()
            }
            if (wasFallback) {
                val fallbackSource = ApiConfig.get().getSource(sourceKey)
                _toastEvent.tryEmit(str(R.string.detail_switch_site, fallbackSource?.name ?: sourceKey))
            }
            if (isSourceErrorMsg(absXml.msg)) {
                if (!rollbackManualSwitch(absXml.msg)) {
                    absXml.msg?.let { _toastEvent.tryEmit(it) }
                    enterEmpty(absXml.msg)
                }
                return
            }
            val detailVideo = videoList[0]
            detailVideo.id = vodId
            if (detailVideo.name.isNullOrEmpty()) detailVideo.name = vodName
            if (detailVideo.name.isNullOrEmpty()) detailVideo.name = "TVBox"
            if (detailVideo.pic.isNullOrEmpty() && vodPicture.isNotEmpty()) {
                detailVideo.pic = vodPicture
            }
            val keep = vodInfo?.takeIf { it.sourceKey == detailVideo.sourceKey }
            val keepFlag = keep?.playFlag
            val keepIndex = keep?.playIndex
            var info = VodInfo.fromVideo(detailVideo)
            info = info.copy(sourceKey = detailVideo.sourceKey)
            sourceKey = detailVideo.sourceKey ?: sourceKey

            val recordKey = sourceKey
            val recordId = vodId
            viewModelScope.launch {
                val record = withContext(Dispatchers.IO) {
                    if (HistoryHelper.isIncognito()) null else AppGraph.historyRepository.getVodInfo(recordKey, recordId)
                }
                if (detailToken != detailBuildToken || sourceKey != recordKey || vodId != recordId) return@launch
                info = if (record != null) {
                    info.copy(
                        playIndex = maxOf(record.playIndex, 0),
                        playFlag = record.playFlag,
                        playerCfg = record.playerCfg,
                        reverseSort = record.reverseSort,
                    )
                } else {
                    info.copy(playIndex = 0, playFlag = null, playerCfg = "", reverseSort = false)
                }
                if (info.reverseSort) info.reverse()
                if (info.playFlag == null || info.seriesMap?.containsKey(info.playFlag) != true) {
                    info = info.copy(playFlag = info.seriesMap?.keys?.firstOrNull())
                }
                if (keepFlag != null && info.seriesMap?.containsKey(keepFlag) == true) {
                    info = info.copy(
                        playFlag = keepFlag,
                        playIndex = (keepIndex ?: 0).coerceIn(0, (info.seriesMap?.get(keepFlag)?.size ?: 1) - 1),
                    )
                }
                val restored = restoredSelection(info)
                info = info.copy(playFlag = restored.first, playIndex = restored.second)
                resetEngineState(keepChips = true)
                val playingList = info.seriesMap?.get(info.playFlag)
                if (!playingList.isNullOrEmpty()) {
                    info = info.copy(playIndex = info.playIndex.coerceIn(0, playingList.size - 1))
                }
                publishVodInfo(info)
                if (searchTitle.isEmpty() && !info.name.isNullOrEmpty()) {
                    searchTitle = info.name.orEmpty().trim()
                    startSourceSearch()
                }
                vodName = detailVideo.name ?: vodName
                if (!playingList.isNullOrEmpty()) switchSnapshot = null
                _pageState.value = PageState.Ready
                bumpRevision()
                loadAiSummary(info)
                if (pendingAutoPlay) {
                    val fromSwitch = autoPlayFromSourceSwitch
                    pendingAutoPlay = false
                    autoPlayFromSourceSwitch = false
                    if (fromSwitch) {
                        // 换源/自动换源续播：SwitchRollback 起播但不改播放模式
                        // （enterFullScreen=false、不设 Inline），_playMode 保持换源前的值。
                        com.github.avbox.osc.util.DiagLog.i("SRC", "autoPlay after detail ready playMode=${_playMode.value}")
                        applyPlaybackEntry(DetailPlaybackEntry.SwitchRollback, resumable = true)
                    } else {
                        // 首次从外部跳进详情（历史/搜索/首页点播放）：走原播放入口，
                        // 不依赖 playingList（播放流程自己会加载线路），否则历史播放按钮失效。
                        com.github.avbox.osc.util.DiagLog.i("PLAY", "autoPlay first entry -> onPlayRequested(Episode)")
                        onPlayRequested(DetailPlaybackEntry.Episode)
                    }
                }
                if (playingList.isNullOrEmpty()) {
                    if (retryDetailOnce("no-line")) return@launch
                    AppLog.i("echo-detail-no-line key=$sourceKey id=$vodId name=${info.name}")
                    _toastEvent.tryEmit(str(R.string.detail_no_playable_content))
                }
            }
        } else {
            if (fallbackLoadingCandidate) {
                if (retryDetailOnce("empty-candidate")) return
                fallbackLoadingCandidate = false
                cancelDetailTimeout()
                loadNextFallbackCandidate()
                return
            }
            handleEmptyDetail(absXml)
        }
    }

    private fun handleEmptyDetail(data: AbsXml?) {
        val msg = data?.msg.orEmpty()
        if (isSourceErrorMsg(msg)) {
            if (rollbackManualSwitch(msg)) return
            if (fallbackToPreviousTarget(msg)) return
            AppLog.i("echo-detail-finish reason=source-msg msg=$msg key=$sourceKey id=$vodId")
            resetEngineState(keepChips = false)
            _toastEvent.tryEmit(msg)
            _finishEvent.tryEmit(Unit)
            return
        }
        if (retryDetailOnce("empty-detail")) return
        if (fallbackActive) {
            fallbackLoadingCandidate = false
            loadNextFallbackCandidate()
        } else {
            AppLog.i("echo-detail-empty key=$sourceKey id=$vodId name=$vodName")
            if (!rollbackManualSwitch()) enterEmpty()
        }
    }

    private fun fallbackToPreviousTarget(reason: String?): Boolean {
        val previous = navStack.pop() ?: return false
        applyTarget(previous)
        if (!reason.isNullOrEmpty()) _toastEvent.tryEmit(reason)
        return true
    }

    private fun startSourceSearch() {
        val title = searchTitle.ifEmpty { vodName.trim() }
        if (title.isEmpty()) return
        if (searchJob?.isActive == true && searchTitle == title) return

        searchTitle = title
        searchToken = SEARCH_SEQ.incrementAndGet()
        val tokenStr = "detail_$searchToken"

        val sources = ApiConfig.get().getSourceBeanList()
            .filter { it.isSearchable() && it.key != sourceKey }
        // 设置可能刚改过：按当前值重建信号量
        val configured = detailSearchConcurrency()
        if (configured != detailSemaphorePermits) {
            detailSemaphorePermits = configured
            semaphore = Semaphore(configured)
        }
        com.github.avbox.osc.util.DiagLog.i("SRC", "start title=$title sources=${sources.size} concurrency=$configured")
        _sourcesSearching.value = sources.isNotEmpty()
        if (sources.isEmpty()) return

        // 简单直接：所有源并发搜，谁先回来谁先上列表，不做等待与配对
        searchJob = viewModelScope.launch {
            try {
                withTimeoutOrNull(SOURCE_SEARCH_TOTAL_BUDGET_MS) {
                    sources.map { bean ->
                        launch {
                            runCatching {
                                semaphore.withPermit {
                                    searchCaller.getSearch(bean.key, title, tokenStr)
                                }
                            }.onFailure { AppLog.e("DetailViewModel", it) }
                        }
                    }
                }
            } finally {
                if (tokenStr == currentTokenStr()) {
                    _sourcesSearching.value = false
                    com.github.avbox.osc.util.DiagLog.i("SRC", "done chips=${_sourceChips.value.size}")
                }
            }
        }
    }

    private fun onSearchResult(data: AbsXml?) {
        val info = data ?: run {
            com.github.avbox.osc.util.DiagLog.i("SRC", "result null")
            return
        }
        val videos = info.movie?.videoList.orEmpty()
        com.github.avbox.osc.util.DiagLog.i(
            "SRC",
            "result key=${info.sourceKey} n=${videos.size} token=${info.searchToken}",
        )
        if (videos.isEmpty()) return
        // token 过期也接受：只要搜索标题没变，结果就有效
        // （startSourceSearch 可能被重复触发导致 token 变化）

        val fresh = videos.filter { v ->
            if (v.id.isNullOrEmpty()) return@filter false
            if (v.sourceKey == sourceKey) return@filter false
            if (usedSourceKeys.contains(v.sourceKey)) return@filter false
            isSameTitle(v.name, v.year, searchTitle)
        }.filter { candidateKeys.add(candidateKey(it)) }

        com.github.avbox.osc.util.DiagLog.i("SRC", "hit ${info.sourceKey} total=${videos.size} fresh=${fresh.size}")

        // 规则一条都没命中时，交给 AI 再判断一次（AI 不可用则跳过）
        if (fresh.isEmpty() && com.github.avbox.osc.ai.AiClient.isReady() &&
            com.github.avbox.osc.util.KV.get(com.github.avbox.osc.util.KVKeys.AI_JUDGE_SOURCE, true)
        ) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { aiJudgeAndAdd(info, videos) }
                    .onFailure { AppLog.e("DetailViewModel", it) }
            }
            return
        }
        if (fresh.isNotEmpty()) {
            synchronized(fallbackCandidates) { fallbackCandidates.addAll(fresh) }
            publishSourceChips()
            if (fallbackActive && fallbackAutoSwitch && !fallbackLoadingCandidate) loadNextFallbackCandidate()
        }
    }

    /** 规则没命中时用 AI 判断，命中的直接加进换源列表。 */
    private suspend fun aiJudgeAndAdd(info: AbsXml, videos: List<Movie.Video>) {
        val mine = vodInfo ?: return
        val target = buildString {
            append(mine.name.orEmpty())
            if (mine.year > 0) append(" (").append(mine.year).append(')')
            val s = seasonOf(mine.name)
            if (s > 0) append(" 第").append(s).append("季")
            val e = editionOf(mine.name)
            if (e.isNotEmpty()) append(" [").append(e).append(']')
        }
        val pool = videos.filter { v ->
            !v.id.isNullOrEmpty() && v.sourceKey != sourceKey &&
                !usedSourceKeys.contains(v.sourceKey) && !candidateKeys.contains(candidateKey(v))
        }.take(12)
        if (pool.isEmpty()) return
        val lines = pool.mapIndexed { i, v ->
            com.github.avbox.osc.ai.AiSourceJudge.describe(
                i, v.name, v.year, seasonOf(v.name), editionOf(v.name),
            )
        }
        val matched = com.github.avbox.osc.ai.AiSourceJudge.match(target, lines) ?: return
        com.github.avbox.osc.util.DiagLog.i("SRC", "ai matched ${matched.size}/${pool.size} for ${info.sourceKey}")
        if (matched.isEmpty()) return
        val picked = matched.mapNotNull { pool.getOrNull(it) }
            .filter { candidateKeys.add(candidateKey(it)) }
        if (picked.isEmpty()) return
        synchronized(fallbackCandidates) { fallbackCandidates.addAll(picked) }
        withContext(Dispatchers.Main) { publishSourceChips() }
    }

    private fun currentTokenStr(): String = "detail_$searchToken"

    /** 剧名主体：去掉季数、年份、画质、语言、括号内容、标点，只留纯剧名。 */
    private fun titleBase(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.lowercase()
            // 版本标记（由 editionOf 单独比较，这里先剔除）
            .replace(Regex("剧场版|电影版|大电影|the\\s*movie|movie"), "")
            .replace(Regex("真人版|真人剧|电视剧版"), "")
            .replace(Regex("动画版|动漫版|动画"), "")
            .replace(Regex("特别篇|番外篇|番外|外传|ova|oad|\\bsp\\b"), "")
            .replace(Regex("合集|总集篇|回顾篇|合集篇"), "")
            .replace(Regex("前传|序章|后传|续篇|续集"), "")
            .replace(Regex("重制版|重置版|新版|remake"), "")
            .replace(Regex("未删减|完整版|导演剪辑版|加长版|extended|unrated"), "")
            .replace(Regex("第[一二三四五六七八九十0-9]+[季部]"), "")
            .replace(Regex("(?i)(?<![a-z])s\\d{1,2}(?![0-9])"), "")
            .replace(Regex("(?i)\\bseason\\s*\\d+"), "")
            .replace(Regex("[（(\\[【].*?[)）\\]】]"), "")
            .replace(Regex("(?<![0-9])(19|20)\\d{2}(?![0-9])"), "")
            .replace(Regex("(?i)(?<![a-z0-9])(1080p?|720p?|2160p?|480p?|4k|8k|hdr|fhd|uhd|hd)(?![a-z0-9])"), "")
            .replace(Regex("(?i)(?<![a-z0-9])(bluray|web-?dl|webrip|hdtv|remux|x264|x265|h264|h265|hevc|avc)(?![a-z0-9])"), "")
            .replace(Regex("(?i)(国语|粤语|日语|英语|中字|双字|简中|繁中|中英)"), "")
            .replace(Regex("[\\s\\p{Punct}·・—－_:：,，。.、!！?？]"), "")
            .trim()
    }

    /** 季数：0 表示未标注。 */
    private fun seasonOf(raw: String?): Int {
        if (raw.isNullOrBlank()) return 0
        Regex("第([一二三四五六七八九十0-9]+)季").find(raw)?.let { m ->
            val v = m.groupValues.getOrNull(1).orEmpty()
            v.toIntOrNull()?.let { return it }
            val cn = mapOf('一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5,
                '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10)
            if (v.length == 1) cn[v[0]]?.let { return it }
        }
        Regex("(?i)\\bS(\\d{1,2})\\b").find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        Regex("(?i)\\bseason\\s*(\\d{1,2})").find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return 0
    }

    /** 年份：0 表示未标注。 */
    private fun yearOf(raw: String?): Int =
        Regex("\\b(19|20)\\d{2}\\b").find(raw.orEmpty())?.value?.toIntOrNull() ?: 0

    /**
     * 作品版本标记。不同标记绝不能互相匹配，否则「仙逆」会串到「仙逆剧场版」。
     * 返回空串表示正片。
     */
    private fun editionOf(raw: String?): String {
        val t = raw.orEmpty()
        return when {
            // 剧场版 / 电影版 / 大电影
            Regex("剧场版|电影版|大电影|the\\s*movie|movie", RegexOption.IGNORE_CASE).containsMatchIn(t) -> "movie"
            // 真人版 / 电视剧版 / 动画版
            Regex("真人版|真人剧|电视剧版").containsMatchIn(t) -> "live"
            Regex("动画版|动漫版|动画").containsMatchIn(t) -> "anime"
            // 特别篇 / OVA / OAD / SP / 番外 / 外传
            Regex("特别篇|番外篇|番外|外传|ova|oad|\\bsp\\b", RegexOption.IGNORE_CASE).containsMatchIn(t) -> "special"
            // 合集 / 总集篇 / 回顾篇
            Regex("合集|总集篇|回顾篇|合集篇").containsMatchIn(t) -> "compilation"
            // 前传 / 后传 / 续篇 / 第二部
            Regex("前传|序章|后传|续篇|续集").containsMatchIn(t) -> "sequel"
            // 重制 / 重置 / 新版
            Regex("重制版|重置版|新版|remake", RegexOption.IGNORE_CASE).containsMatchIn(t) -> "remake"
            // 未删减 / 完整版 / 导演剪辑版
            Regex("未删减|完整版|导演剪辑版|加长版|extended|unrated", RegexOption.IGNORE_CASE).containsMatchIn(t) -> "uncut"
            else -> ""
        }
    }

    /**
     * 判断候选是否与当前影片是同一部。
     * 规则：剧名必须相同；季数双方都有时必须相同；年份双方都有时必须相同；
     * 剧场版/特别篇/合集等类型标记必须一致。
     */
    private fun isSameTitle(candidateName: String?, candidateYear: Int, target: String): Boolean {
        val mine = vodInfo ?: return false
        val myName = mine.name.orEmpty()
        if (titleBase(myName) != titleBase(candidateName)) return false
        // 类型标记必须一致
        if (editionOf(myName) != editionOf(candidateName)) return false
        // 季数规则：
        //   双方都有 -> 必须相同
        //   只有一方有 -> 仅当那一方是第 1 季时才允许（「第一季」常等同于未标季的正片）
        //                第 2 季及以上必须明确对上，不能匹配到未标季的条目
        val mySeason = seasonOf(myName)
        val cSeason = seasonOf(candidateName)
        if (mySeason > 0 && cSeason > 0) {
            if (mySeason != cSeason) return false
        } else if (mySeason > 0) {
            if (mySeason != 1) return false
        } else if (cSeason > 0) {
            if (cSeason != 1) return false
        }
        // 年份：双方都有才比较
        val myYear = if (mine.year > 0) mine.year else yearOf(myName)
        val cy = if (candidateYear > 0) candidateYear else yearOf(candidateName)
        if (myYear > 0 && cy > 0 && myYear != cy) return false
        return true
    }

    private fun publishSourceChips() {
        val candidates = synchronized(fallbackCandidates) { fallbackCandidates.toList() }
        _sourceChips.value = candidates
            .filter { !usedSourceKeys.contains(it.sourceKey) && it.sourceKey != sourceKey }
            .map { video ->
                val key = video.sourceKey.orEmpty()
                SourceChip(key, ApiConfig.get().getSource(key)?.name ?: key)
            }
            .distinctBy { it.key }
    }

    fun candidateForKey(key: String): Movie.Video? =
        synchronized(fallbackCandidates) { fallbackCandidates.firstOrNull { it.sourceKey == key } }

    fun switchSource(video: Movie.Video) {
        // 用 playSignal>0 判断"本页已起播过"（全屏/内嵌都算），不能用 _fullScreen——
        // 内嵌模式在播放但 fullScreen=false，会导致换源后不自动续播、一直转圈。
        val wasPlaying = switchSnapshot?.wasPlaying ?: (_playSignal.value > 0)
        stopPlaybackForSwitch()
        captureFallbackEpisode()
        detailRetryTarget = null
        usedSourceKeys.add(video.sourceKey.orEmpty())
        vodName = video.name ?: vodName
        vodPicture = video.pic ?: vodPicture
        resetEngineState(keepChips = true)
        // 本页已起播过 → 新源数据 Ready 后要自动续播，否则只显示"正在切换片源"转圈不播放
        pendingAutoPlay = wasPlaying
        autoPlayFromSourceSwitch = true
        com.github.avbox.osc.util.DiagLog.i("SRC", "switchSource to=${video.sourceKey} wasPlaying=$wasPlaying playSignal=${_playSignal.value} pendingAutoPlay=$pendingAutoPlay")
        loadDetail(video.id.orEmpty(), video.sourceKey.orEmpty())
    }

    private fun stopPlaybackForSwitch() {
        val info = vodInfo ?: return
        if (switchSnapshot == null) {
            switchSnapshot = SwitchSnapshot(
                info,
                vodId,
                sourceKey,
                firstsourceKey,
                vodName,
                vodPicture,
                // 内嵌模式在播放但 fullScreen=false，用 _fullScreen 记快照会导致
                // 换源失败回退时 resumable=false 不起播、一直转圈
                wasPlaying = _playSignal.value > 0,
            )
        }
        sendCommand(PlaybackCommand.StopForSourceSwitch(str(R.string.detail_switching_source)))
    }

    private fun rollbackManualSwitch(reason: String? = null): Boolean {
        val snapshot = switchSnapshot ?: return false
        if (snapshot.vodInfo.seriesMap?.get(snapshot.vodInfo.playFlag).isNullOrEmpty()) return false
        switchSnapshot = null
        nextDetailRequestToken()
        publishVodInfo(snapshot.vodInfo)
        vodId = snapshot.vodId
        sourceKey = snapshot.sourceKey
        firstsourceKey = snapshot.firstsourceKey
        vodName = snapshot.vodName
        vodPicture = snapshot.vodPicture
        resetEngineState(keepChips = true)
        _toastEvent.tryEmit(
            if (reason.isNullOrEmpty()) {
                str(R.string.detail_switch_failed)
            } else {
                str(R.string.detail_switch_failed_reason, reason)
            },
        )
        _pageState.value = PageState.Ready
        bumpRevision()
        applyPlaybackEntry(DetailPlaybackEntry.SwitchRollback, resumable = snapshot.wasPlaying)
        return true
    }

    private fun enterEmpty(msg: String? = null) {
        sendCommand(PlaybackCommand.ClearSourceSwitchTip)
        AppLog.i("echo-detail-empty-state msg=$msg key=$sourceKey id=$vodId")
        _pageState.value = PageState.Empty(msg)
    }

    fun startFallbackAfterLinesExhausted(): Boolean = startFallbackIfNeeded(auto = true, fromLinesExhausted = true)

    private fun startFallbackIfNeeded(auto: Boolean, fromLinesExhausted: Boolean = false): Boolean {
        val currentSource = ApiConfig.get().getSource(sourceKey)
        if (currentSource != null && !currentSource.isChangeable()) return false
        if (fallbackActive) return true
        val title = (if (vodInfo?.name.isNullOrEmpty()) vodName else vodInfo?.name).orEmpty().trim()
        if (title.isEmpty()) return false
        // 自动换源（线路耗尽）是播放中触发的，新源 Ready 后要自动续播，
        // 否则只显示"正在切换片源"转圈不播放。
        pendingAutoPlay = true
        autoPlayFromSourceSwitch = true
        fallbackKeepCurrentDetail = fromLinesExhausted && vodInfo != null && !vodInfo?.seriesMap.isNullOrEmpty()
        captureFallbackEpisode()
        searchTitle = title
        usedSourceKeys.add(sourceKey)
        fallbackActive = true
        fallbackAutoSwitch = auto
        triedKeys.add(candidateKey(sourceKey, vodId))
        loadNextFallbackCandidate()
        return fallbackActive
    }

    private fun loadNextFallbackCandidate() {
        while (true) {
            val video = synchronized(fallbackCandidates) {
                val index = fallbackCandidates.indexOfFirst { isAutoSwitchable(it.sourceKey.orEmpty()) }
                if (index < 0) null else fallbackCandidates.removeAt(index)
            } ?: break
            val cKey = candidateKey(video)
            if (usedSourceKeys.contains(video.sourceKey) || !triedKeys.add(cKey)) continue
            fallbackLoadingCandidate = true
            fallbackActive = true
            fallbackAutoSwitch = true
            usedSourceKeys.add(video.sourceKey.orEmpty())
            vodName = video.name ?: vodName
            vodPicture = video.pic ?: vodPicture
            publishSourceChips()
            scheduleDetailTimeout()
            loadDetailInternal(video.id.orEmpty(), video.sourceKey.orEmpty(), detailRequestToken)
            return
        }
        publishSourceChips()
        if (!_sourcesSearching.value) finishFallbackWithoutResult()
    }

    private fun isAutoSwitchable(key: String): Boolean {
        if (key.isEmpty()) return false
        val source = ApiConfig.get().getSource(key) ?: return false
        return source.isChangeable()
    }

    private fun loadDetailInternal(vid: String, key: String, requestToken: Int) {
        vodId = vid
        sourceKey = key
        firstsourceKey = key
        refreshCollectState(sourceKey, vodId)
        sourceViewModel.getDetail(sourceKey, vodId, true, requestToken)
    }

    private fun finishFallbackWithoutResult() {
        val keep = fallbackKeepCurrentDetail
        resetEngineState(keepChips = true)
        if (!keep && rollbackManualSwitch()) return
        if (!keep && _pageState.value != PageState.Ready) {
            enterEmpty()
        }
    }

    private fun scheduleDetailTimeout() {
        if (detailTimeoutScheduled) return
        detailTimeoutScheduled = true
        detailTimeoutJob = viewModelScope.launch {
            delay(DETAIL_FALLBACK_DETAIL_TIMEOUT_MS)
            detailTimeoutScheduled = false
            if (fallbackLoadingCandidate) {
                fallbackLoadingCandidate = false
                sourceViewModel.cancelDetail()
                loadNextFallbackCandidate()
            }
        }
    }

    private fun cancelDetailTimeout() {
        detailTimeoutScheduled = false
        detailTimeoutJob?.cancel()
        detailTimeoutJob = null
        detailRetryJob?.cancel()
        detailRetryJob = null
    }

    private fun captureFallbackEpisode() {
        val info = vodInfo
        fallbackEpisode = null
        fallbackEpisodeIndex = -1
        if (info?.seriesMap == null || info.playFlag.isNullOrEmpty()) return
        val list = info.seriesMap?.get(info.playFlag) ?: return
        if (list.isEmpty()) return
        fallbackEpisodeIndex = info.playIndex.coerceIn(0, list.size - 1)
        fallbackEpisode = list[fallbackEpisodeIndex]
    }

    private fun restoredSelection(info: VodInfo): Pair<String?, Int> {
        val episode = fallbackEpisode
        if (episode == null || fallbackEpisodeIndex < 0 || info.seriesMap == null) {
            return info.playFlag to info.playIndex
        }
        val preferredFlag = info.playFlag
        val preferredList = info.seriesMap?.get(preferredFlag)
        var matched = findMatchingEpisodeIndex(episode, preferredList)
        if (matched >= 0) {
            return preferredFlag to matched
        }
        for (flag in info.seriesFlags.orEmpty()) {
            if (flag.name.isNullOrEmpty() || flag.name == preferredFlag) continue
            matched = findMatchingEpisodeIndex(episode, info.seriesMap?.get(flag.name))
            if (matched >= 0) {
                return flag.name to matched
            }
        }
        if (preferredList != null && preferredList.isNotEmpty()) {
            return preferredFlag to fallbackEpisodeIndex.coerceIn(0, preferredList.size - 1)
        }
        return preferredFlag to info.playIndex
    }

    private fun resetEngineState(keepChips: Boolean) {
        fallbackActive = false
        fallbackAutoSwitch = false
        fallbackKeepCurrentDetail = false
        fallbackLoadingCandidate = false
        detailTimeoutScheduled = false
        cancelDetailTimeout()
        triedKeys.clear()
        if (!keepChips) {
            synchronized(fallbackCandidates) { fallbackCandidates.clear() }
            candidateKeys.clear()
        }
        publishSourceChips()
    }

    fun destroyEngine() {
        cancelDetailTimeout()
        sourceViewModel.cancelDetail()
        searchCaller.cancelSearch()
        Thunder.cancelPendingParse()
    }

    private fun candidateKey(video: Movie.Video): String =
        (video.sourceKey ?: "") + "|" + (video.id ?: "")

    private fun candidateKey(key: String, id: String): String = "$key|$id"

    fun onEpisodeClick(position: Int) {
        val info = vodInfo ?: return
        val list = info.seriesMap?.get(info.playFlag) ?: return
        if (position < 0 || position >= list.size) return
        if (position != manualLineSwitchTargetIndex) manualLineSwitchPending = false
        warmUpEpisode(info, position)
        commitVodInfo(info.copy(playIndex = position))
        onPlayRequested(DetailPlaybackEntry.Episode)
    }

    /**
     * 点击选集先做一次 TCP/TLS 预连接，等解析出地址时握手已完成，首帧明显更快。
     */
    private fun warmUpEpisode(info: VodInfo, position: Int) {
        runCatching {
            val series = info.seriesMap?.get(info.playFlag)?.getOrNull(position) ?: return
            val url = series.url?.takeIf { it.startsWith("http") } ?: return
            com.github.avbox.osc.net.Preconnect.warm(url, headerMapForCurrentSource())
        }.onFailure { com.github.avbox.osc.util.AppLog.e("DetailViewModel", it) }
    }

    /**
     * 把当前线路的指定集数加入离线缓存队列。
     * 返回实际入队的集数，0 表示没有可缓存的地址。
     */
    fun cacheEpisodes(positions: Collection<Int>): Int {
        val info = vodInfo ?: return 0
        val list = info.seriesMap?.get(info.playFlag) ?: return 0
        val name = info.name ?: return 0
        val headers = headerMapForCurrentSource()
        var count = 0
        positions.forEach { idx ->
            val series = list.getOrNull(idx) ?: return@forEach
            val url = series.url ?: return@forEach
            val epName = series.name ?: (idx + 1).toString()
            if (url.isBlank()) return@forEach
            val queued = OfflineStore.enqueue(name, epName, url, headers)
            if (queued.isNotEmpty()) count++
        }
        return count
    }

    /**
     * 缓存前先独立解析每集的真实地址，成功一集入队一集。
     * 播放器解析过的地址一次一签，直接拿来下载会 403，所以必须单独解析。
     */
    fun cacheEpisodesResolved(positions: Collection<Int>, onDone: (ok: Int, fail: Int) -> Unit) {
        val info = vodInfo ?: run {
            com.github.avbox.osc.util.DiagLog.i("CACHE", "cache resolve abort: no vodInfo")
            onDone(0, 0)
            return
        }
        val list = info.seriesMap?.get(info.playFlag) ?: run {
            com.github.avbox.osc.util.DiagLog.i("CACHE", "cache resolve abort: no seriesMap")
            onDone(0, 0)
            return
        }
        val name = info.name ?: return
        val headers = headerMapForCurrentSource()
        com.github.avbox.osc.util.DiagLog.i("CACHE", "cache resolve start name=$name count=${positions.size}")
        viewModelScope.launch(Dispatchers.IO) {
            var ok = 0
            var fail = 0
            var firstQueuedKey: String? = null
            // 并行解析：串行的话每集都要等 spider，几十集就是几十秒。
            // Ghost 的做法是所有任务同时起来；这里用固定并发（4）避免压垮 spider。
            val semaphore = Semaphore(4)
            val results = positions.map { idx ->
                async {
                    val series = list.getOrNull(idx) ?: return@async null
                    val epName = series.name ?: (idx + 1).toString()
                    semaphore.withPermit {
                        // 源站一次可能给多条线路，且每次解析会轮换到不同线路；
                        // 播放链路会自动换线路，缓存原来只取第一条，拿到连不通的线路就必然下载失败。
                        // 这里最多重新解析 3 次，逐条探测，取第一条真正连得通的。
                        var chosen: com.github.avbox.osc.player.DirectLinkResolver.Resolved? = null
                        var chosenProbe: com.github.avbox.osc.download.kernel.GhostProbe.Result? = null
                        var fallback: com.github.avbox.osc.player.DirectLinkResolver.Resolved? = null
                        var chosenIdx = -1
                        // 线路顺序：当前线路优先，其余线路按播放链路的顺序（播放失败时就是这么换线的）
                        val currentSeries = list.getOrNull(idx)
                        val orderedFlags = ArrayList<String>()
                        info.playFlag?.let { orderedFlags.add(it) }
                        com.github.avbox.osc.data.EpisodeMatcher.lineFlagsInDisplayOrder(info).forEach { f ->
                            if (!orderedFlags.contains(f)) orderedFlags.add(f)
                        }
                        kotlinx.coroutines.withTimeoutOrNull(150_000L) {
                            for (flag in orderedFlags) {
                                val targetList = info.seriesMap?.get(flag) ?: continue
                                val tIdx = if (flag == info.playFlag) {
                                    idx
                                } else {
                                    com.github.avbox.osc.data.EpisodeMatcher.sameEpisodeIndex(currentSeries, targetList, idx)
                                }
                                if (tIdx < 0 || tIdx >= targetList.size) continue
                                // 当前线路多重试几次（源站每次解析可能轮换线路），其余线路各试一次
                                val attempts = if (flag == info.playFlag) 3 else 1
                                for (attempt in 0 until attempts) {
                                    // 单集解析加 45s 超时：spider 慢时 20s 太紧会全部超时
                                    val cands = runCatching {
                                        kotlinx.coroutines.withTimeoutOrNull(45_000L) {
                                            com.github.avbox.osc.player.DirectLinkResolver.resolveCandidates(info, flag, tIdx)
                                        }
                                    }.getOrNull().orEmpty()
                                    if (cands.isEmpty()) continue
                                    if (fallback == null) fallback = cands.first()
                                    for (c in cands) {
                                        val p = com.github.avbox.osc.download.kernel.DownloadKernel.probe(c.url, c.headers)
                                        com.github.avbox.osc.util.DiagLog.i(
                                            "CACHE",
                                            "cache probe $name / $epName flag=$flag try=$attempt ok=${p.ok} size=${p.size} range=${p.supportsRange} proto=${p.protocol} err=${p.error} url=${c.url.take(60)}",
                                        )
                                        if (p.ok) {
                                            chosen = c
                                            chosenProbe = p
                                            chosenIdx = tIdx
                                            break
                                        }
                                    }
                                    if (chosen != null) break
                                }
                                if (chosen != null) break
                            }
                        }
                        // 全部线路都探不通时，再试播放链路已经解析出的地址（先探测验证，一次性签名不过就丢弃）
                        if (chosen == null) {
                            val played = com.github.avbox.osc.data.ResolvedUrlStore.get(name, epName)
                            if (!played.isNullOrBlank()) {
                                val p = runCatching {
                                    com.github.avbox.osc.download.kernel.DownloadKernel.probe(played, headers)
                                }.getOrNull()
                                com.github.avbox.osc.util.DiagLog.i(
                                    "CACHE",
                                    "cache probe $name / $epName played-url ok=${p?.ok} err=${p?.error} url=${played.take(60)}",
                                )
                                if (p != null && p.ok) {
                                    chosen = com.github.avbox.osc.player.DirectLinkResolver.Resolved(played, headers, info.playFlag)
                                    chosenProbe = p
                                }
                            }
                        }
                        // 全部候选都探不通时仍入队第一条：探测可能比真实下载严格，
                        // 保持原有行为不比现在差，由下载层自己再报错。
                        val resolved = chosen ?: fallback
                        if (resolved == null) {
                            com.github.avbox.osc.util.DiagLog.i("CACHE", "cache resolve fail/timeout $name / $epName")
                            AppLog.i("echo-cache resolve failed/timeout: $name / $epName")
                            null
                        } else {
                            val probe = chosenProbe
                            if (probe != null && probe.ok && probe.size > 0 && probe.supportsRange) {
                                // 支持断点 → 启用 Ghost 内核（动态拆分+自动加速+.ghd断点）
                                com.github.avbox.osc.download.kernel.GhostConfig.enabled = true
                                // 首次启用时补齐内置身份预设（用户自己配的不覆盖）
                                com.github.avbox.osc.download.kernel.GhostConfig.initDefaultIdentity()
                            }
                            val queued = OfflineStore.enqueue(
                                name,
                                epName,
                                resolved.url,
                                resolved.headers,
                                sourceKey = info.sourceKey,
                                vodId = info.id,
                                playFlag = resolved.flag ?: info.playFlag,
                                playIndex = if (chosen != null) chosenIdx else idx,
                                seriesRawUrl = series.url,
                            )
                            if (queued.isNotEmpty() && probe != null && probe.ok && probe.size > 0) {
                                OfflineStore.updateProbeInfo(queued, probe.size, -1L)
                            }
                            // 自动测速：拿到直链后立刻测一下，用户在下载页就能看到真实速度
                            if (queued.isNotEmpty() && probe != null && probe.ok) {
                                OfflineStore.probeAndSpeed(queued)
                            }
                            com.github.avbox.osc.util.DiagLog.i(
                                "CACHE",
                                "cache resolve ok $name / $epName probed=${chosen != null} url=${resolved.url.take(70)} queued=${queued.isNotEmpty()}",
                            )
                            if (queued.isNotEmpty()) queued else null
                        }
                    }
                }
            }.awaitAll()
            results.forEach { q ->
                if (q != null) {
                    ok++
                    if (firstQueuedKey == null) firstQueuedKey = q
                } else fail++
            }
            com.github.avbox.osc.util.DiagLog.i("CACHE", "cache resolve done name=$name ok=$ok fail=$fail")
            withContext(Dispatchers.Main) { onDone(ok, fail) }
        }
    }

    fun isCached(position: Int): Boolean {
        val info = vodInfo ?: return false
        val list = info.seriesMap?.get(info.playFlag) ?: return false
        val series = list.getOrNull(position) ?: return false
        val epName = series.name ?: return false
        return OfflineStore.isOffline(info.name ?: return false, epName)
    }

    private fun headerMapForCurrentSource(): Map<String, String> {
        return runCatching {
            val key = vodInfo?.sourceKey ?: return emptyMap()
            val bean = ApiConfig.get().getSource(key) ?: return emptyMap()
            bean.header ?: emptyMap()
        }.getOrElse { emptyMap() }
    }

    fun onFlagClick(flagName: String) {
        val info = vodInfo ?: return
        if (info.playFlag == flagName) return
        val oldList = info.seriesMap?.get(info.playFlag)
        val currentIndex = info.playIndex.coerceAtLeast(0)
        val currentSeries = oldList?.getOrNull(currentIndex)
        val newList = info.seriesMap?.get(flagName)
        val newIndex = if (newList != null && newList.isNotEmpty()) {
            findSameEpisodeIndex(currentSeries, newList, currentIndex)
        } else {
            info.playIndex
        }
        manualLineSwitchPending = true
        manualLineSwitchTargetIndex = newIndex
        _qualityOptions.value = emptyList()
        _qualitySelected.value = 0
        commitVodInfo(info.copy(playFlag = flagName, playIndex = newIndex))
        // 手动换线路后若已在播放态，立即用新线路重播（上游也缺这步导致点击无效）
        if (_playSignal.value > 0) {
            com.github.avbox.osc.util.DiagLog.i("PLAY", "manual line switch -> replay flag=$flagName idx=$newIndex")
            _playSignal.value += 1
        }
    }

    fun toggleReverse() {
        val info = vodInfo ?: return
        val list = info.seriesMap?.get(info.playFlag) ?: return
        if (list.size <= 1) return
        info.reverse()
        commitVodInfo(info.copy(reverseSort = !info.reverseSort, playIndex = (list.size - 1) - info.playIndex))
    }

    fun toggleCollect() {
        val info = vodInfo ?: return
        val key = sourceKey
        if (_collected.value) {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    AppGraph.collectRepository.deleteVodCollect(key, info)
                } catch (th: Throwable) {
                    AppLog.e("DetailViewModel", "collect delete failed: " + th, th)
                }
            }
            _toastEvent.tryEmit(str(R.string.toast_removed_from_collect))
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    AppGraph.collectRepository.insertVodCollect(key, info)
                } catch (th: Throwable) {
                    AppLog.e("DetailViewModel", "collect insert failed: " + th, th)
                }
            }
            _toastEvent.tryEmit(str(R.string.toast_added_to_collect))
        }
        _collected.value = !_collected.value
    }

    fun saveFollow(days: Set<Int>, hour: Int) {
        val info = vodInfo ?: return
        val key = sourceKey
        val vid = vodId
        viewModelScope.launch(Dispatchers.IO) {
            try {
                AppGraph.followRepository.upsert(key, info, days, hour)
                val record = AppGraph.followRepository.find(key, vid)
                withContext(Dispatchers.Main) { _follow.value = record }
            } catch (th: Throwable) {
                AppLog.e("DetailViewModel", "follow save failed: " + th, th)
            }
        }
        _toastEvent.tryEmit(str(R.string.toast_follow_saved))
    }

    private fun updateQualityOptions(result: org.json.JSONObject?) {
        val options = ArrayList<String>()
        try {
            val value = result?.opt("url")
            val urls = when (value) {
                is org.json.JSONArray -> value
                is String -> org.json.JSONArray(value)
                else -> null
            }
            if (urls != null) {
                var i = 0
                while (i + 1 < urls.length()) {
                    options.add(urls.optString(i))
                    i += 2
                }
            }
        } catch (ignored: Throwable) {
            AppLog.d("DetailViewModel", "quality url list parse failed, keep empty options")
        }
        if (options == _qualityOptions.value) return
        _qualityOptions.value = options
        _qualitySelected.value = 0
    }

    fun switchQuality(position: Int) {
        sendCommand(PlaybackCommand.SelectQuality(position))
    }

    fun onQualitySelectionAccepted(position: Int) {
        _qualitySelected.value = position
    }

    private fun sendCommand(command: PlaybackCommand) {
        playbackCommandChannel.trySend(command)
    }

    private fun observeUiEvents() {
        viewModelScope.launch {
            UiEvents.changes.collect { change ->
                if (change is UiChange.PlaybackStarted) onPlaybackStarted()
            }
        }
    }

    private fun onPlaybackStarted() {
        val info = vodInfo ?: return
        val playing = PlaybackService.peek()?.controller()?.vod() ?: return
        if (playing.id != info.id || playing.sourceKey != info.sourceKey) return
        if (playing.playFlag != info.playFlag || playing.playIndex != info.playIndex) return
        val controller = PlaybackService.peek()?.controller() ?: return
        if (!controller.isSameStartedContent()) return
        AppLog.i("echo-history insert on playback-started key=" + sourceKey + "|" + vodId)
        insertVod()
    }

    fun syncEpisodeAfterMusicReturn() {
        val info = vodInfo ?: return
        val playing = PlaybackService.peek()?.controller()?.vod() ?: return
        if (playing.id != info.id) return
        if (playing.playFlag == info.playFlag && playing.playIndex == info.playIndex) return
        syncPlayingVodInfo(playing)
    }

    suspend fun isVideoCollected(video: Movie.Video): Boolean = withContext(Dispatchers.IO) {
        AppGraph.collectRepository.isVodCollect(video.sourceKey, video.id)
    }

    fun toggleVideoCollect(video: Movie.Video, toCollect: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            if (toCollect) {
                AppGraph.collectRepository.insertVodCollect(video.sourceKey, toVodInfo(video))
            } else {
                AppGraph.collectRepository.deleteVodCollect(video.sourceKey, toVodInfo(video))
            }
        }
    }

    private fun syncPlayingVodInfo(playing: VodInfo) {
        val info = vodInfo ?: return
        if (playing.id != info.id || playing.sourceKey != info.sourceKey) return
        val newFlag = playing.playFlag
        if (newFlag.isNullOrEmpty() || info.seriesMap?.containsKey(newFlag) != true) return
        val newList = info.seriesMap?.get(newFlag) ?: return
        if (newList.isEmpty()) return
        val playingList = playing.seriesMap?.get(newFlag)
        val playingSeries = playingList?.getOrNull(playing.playIndex.coerceIn(0, playingList.size - 1))
        val newIndex = findSameEpisodeIndex(playingSeries, newList, playing.playIndex)
        val cfg = playing.playerCfg ?: info.playerCfg
        commitVodInfo(
            info.copy(
                playFlag = newFlag,
                playIndex = newIndex,
                playerCfg = cfg,
                playNote = playNoteOf(info, newFlag, newIndex),
            ),
        )
        AppLog.i("echo-detail sync -> $newFlag/$newIndex")
    }

    private fun insertVod() {
        val info = vodInfo ?: return
        EpisodeTotals.putFromVod(info)
        HistoryWriter.write(firstsourceKey, info.copy(playNote = playNoteOf(info, info.playFlag, info.playIndex)))
    }

    private fun playNoteOf(info: VodInfo, flag: String?, index: Int): String {
        return try {
            info.seriesMap?.get(flag)?.get(index)?.name ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    fun preparePlaySession(): PlaybackSession? {
        val info = vodInfo ?: return null
        val list = info.seriesMap?.get(info.playFlag) ?: return null
        if (list.isEmpty()) return null
        val preview = info.copy(
            playNote = playNoteOf(info, info.playFlag, info.playIndex),
            seriesFlags = copySeriesFlags(info.seriesFlags),
            seriesMap = copySeriesMap(info.seriesMap),
        )
        return PlaybackSession(preview, sourceKey, consumeManualLineSwitch())
    }

    private fun copySeriesFlags(flags: ArrayList<VodInfo.VodSeriesFlag>?): ArrayList<VodInfo.VodSeriesFlag>? {
        if (flags == null) return null
        val copy = ArrayList<VodInfo.VodSeriesFlag>(flags.size)
        for (flag in flags) {
            copy.add(VodInfo.VodSeriesFlag(flag.name))
        }
        return copy
    }

    private fun copySeriesMap(
        map: LinkedHashMap<String?, MutableList<VodInfo.VodSeries>>?,
    ): LinkedHashMap<String?, MutableList<VodInfo.VodSeries>>? {
        if (map == null) return null
        val copy = LinkedHashMap<String?, MutableList<VodInfo.VodSeries>>()
        for ((flag, list) in map) {
            val items = ArrayList<VodInfo.VodSeries>(list.size)
            for (series in list) {
                items.add(VodInfo.VodSeries(series.name, series.url))
            }
            copy[flag] = items
        }
        return copy
    }

    private fun findSameEpisodeIndex(current: VodInfo.VodSeries?, target: List<VodInfo.VodSeries>, fallback: Int): Int {
        if (target.isEmpty()) return 0
        if (target.size == 1) return 0
        if (current == null || current.name.isNullOrEmpty()) {
            return fallback.coerceIn(0, target.size - 1)
        }
        val currentEpisode = extractEpisodeNumber(current.name)
        var matched = -1
        var best = 0
        target.forEachIndexed { i, series ->
            val score = episodeMatchScore(current.name, currentEpisode, series.name)
            if (score > best) {
                best = score
                matched = i
            }
        }
        return if (matched >= 0) matched else fallback.coerceIn(0, target.size - 1)
    }

    private fun findMatchingEpisodeIndex(current: VodInfo.VodSeries?, target: List<VodInfo.VodSeries>?): Int {
        if (target.isNullOrEmpty()) return -1
        if (target.size == 1) return 0
        if (current == null || current.name.isNullOrEmpty()) return -1
        val currentEpisode = extractEpisodeNumber(current.name)
        var matched = -1
        var best = 0
        target.forEachIndexed { i, series ->
            val score = episodeMatchScore(current.name, currentEpisode, series.name)
            if (score > best) {
                best = score
                matched = i
            }
        }
        return matched
    }

    private fun episodeMatchScore(currentName: String?, currentEpisode: Int, targetName: String?): Int {
        if (currentName.isNullOrEmpty() || targetName.isNullOrEmpty()) return 0
        if (targetName.equals(currentName, ignoreCase = true)) return 100
        if (currentEpisode >= 0 && extractEpisodeNumber(targetName) == currentEpisode) return 80
        val currentLower = currentName.lowercase(Locale.ROOT)
        val targetLower = targetName.lowercase(Locale.ROOT)
        if (currentEpisode < 0 && currentName.length >= 2 && targetLower.contains(currentLower)) return 70
        if (currentEpisode < 0 && targetName.length >= 2 && currentLower.contains(targetLower)) return 60
        return 0
    }

    private fun extractEpisodeNumber(name: String?): Int {
        if (name.isNullOrEmpty()) return -1
        return try {
            var text = name.replace(Regex("\\[.*?]|\\(.*?\\)"), "")
            text = text.replace(Regex("(?<![0-9])(19|20)\\d{2}(?![0-9])"), "")
            text = text.lowercase(Locale.ROOT).replace(Regex("2160p|1080p|720p|480p|4k|h26[45]|x26[45]|mp4"), "")

        val matcher = Regex("(?i)(?:ep|第|e|[\\-\\.\\s])\\s?(\\d{1,4})").find(text) // i18n: keep(选集序号匹配关键字)
            if (matcher != null) {
                matcher.groupValues[1].toInt()
            } else {
                val number = text.replace(Regex("\\D+"), "")
                if (number.isNotEmpty()) number.toInt() else -1
            }
        } catch (_: Exception) {
            -1
        }
    }

    override fun onCleared() {
        destroyEngine()
        super.onCleared()
    }

    companion object {
        private val SEARCH_SEQ = java.util.concurrent.atomic.AtomicInteger(0)

        private const val DETAIL_FALLBACK_DETAIL_TIMEOUT_MS = 6000L
        private const val DETAIL_RETRY_DELAY_MS = 700L
        private const val SOURCE_SEARCH_TIMEOUT_MS = 30_000L
        /** 详情页源搜索并发：跟随设置「搜索线程」，下限 16、上限 64。 */
        private fun detailSearchConcurrency(): Int =
            com.github.avbox.osc.util.KV.get(
                com.github.avbox.osc.util.KVKeys.SEARCH_THREADS,
                com.github.avbox.osc.util.KVKeys.SEARCH_THREADS_DEFAULT,
            ).coerceIn(16, 64)

        private const val SOURCE_SEARCH_TOTAL_BUDGET_MS = 25_000L

        private const val SOURCE_EMPTY_MSG = "数据列表" // i18n: keep(源错误消息判据值,只比较不展示)

        internal fun isSourceErrorMsg(msg: String?): Boolean =
            !msg.isNullOrEmpty() && msg != SOURCE_EMPTY_MSG
    }
}
