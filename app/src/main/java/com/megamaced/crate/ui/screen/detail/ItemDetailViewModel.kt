package com.megamaced.crate.ui.screen.detail

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.megamaced.crate.R
import com.megamaced.crate.data.api.ApiResult
import com.megamaced.crate.data.api.CrateApiService
import com.megamaced.crate.data.api.apiCall
import com.megamaced.crate.data.api.dto.SuggestionDto
import com.megamaced.crate.data.api.toUiText
import com.megamaced.crate.data.prefs.AccountPrefs
import com.megamaced.crate.di.DefaultDispatcher
import com.megamaced.crate.domain.LocalSimilarity
import com.megamaced.crate.domain.model.Category
import com.megamaced.crate.domain.model.MediaItem
import com.megamaced.crate.domain.model.UserProfile
import com.megamaced.crate.domain.repository.EnrichmentRepository
import com.megamaced.crate.domain.repository.MediaRepository
import com.megamaced.crate.domain.repository.SettingsRepository
import com.megamaced.crate.ui.components.SuggestionArt
import com.megamaced.crate.ui.components.SuggestionEntry
import com.megamaced.crate.ui.components.SuggestionTarget
import com.megamaced.crate.util.UiText
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ItemDetailUiState(
    val itemId: Long = 0,
    val item: MediaItem? = null,
    val isLoading: Boolean = true,
    val activeAction: DetailAction? = null,
    val errorMessage: UiText? = null,
    val deleted: Boolean = false,
    // True when the loaded item belongs to another user — i.e. visible to us
    // only via a share. Ownership is a superset of write permission.
    val isShared: Boolean = false,
    // True when the item is our own (ownership grants full control including
    // delete + re-share).
    val isOwner: Boolean = false,
    // True when we can add/edit this item — own item OR a read/write share.
    // Delete and re-share stay owner-only regardless (see [isOwner]).
    val canWrite: Boolean = false,
    val sharedByUser: String? = null,
    // Why the item could not be loaded, when there is no cached copy to show
    // instead, or the cached copy is a shared item, which only the fetch says
    // the user may edit: the screen offers [ItemDetailViewModel.retry].
    val loadError: UiText? = null,
)

/** Where the network fetch of the item stands, apart from what Room holds. */
private sealed interface ItemFetch {
    data object Pending : ItemFetch

    data object Done : ItemFetch

    data class Failed(
        val reason: UiText,
    ) : ItemFetch
}

/**
 * The two suggestion rows, kept separate from [ItemDetailUiState] because they
 * load on different schedules and neither should hold up the item itself.
 *
 * Both are already in render shape: mapping them here rather than in
 * composition keeps the work off the recomposition path and out of a subtree
 * that recomposes on every action.
 *
 * [local] is derived from the Room cache, so it is available offline. [online]
 * comes from the server (which in turn calls the enrichment provider), so with
 * no connection it stays empty and the row is simply not rendered.
 */
data class RecommendationsUiState(
    val local: List<SuggestionEntry> = emptyList(),
    val online: List<SuggestionEntry> = emptyList(),
    val onlineSource: String? = null,
)

enum class DetailAction {
    Enrich,
    Strip,
    FetchMarketValue,
    Delete,
}

@HiltViewModel
class ItemDetailViewModel
    @Inject
    constructor(
        savedStateHandle: SavedStateHandle,
        private val mediaRepository: MediaRepository,
        private val enrichmentRepository: EnrichmentRepository,
        private val settingsRepository: SettingsRepository,
        private val api: CrateApiService,
        accountPrefs: AccountPrefs,
        @DefaultDispatcher private val computeDispatcher: CoroutineDispatcher,
    ) : ViewModel() {
        private val itemId: Long = checkNotNull(savedStateHandle["itemId"]) {
            "Detail route requires an itemId argument"
        }

        private val activeAction = MutableStateFlow<DetailAction?>(null)
        private val errorMessage = MutableStateFlow<UiText?>(null)
        private val deleted = MutableStateFlow(false)

        // Write permission for a shared item, learned from the network fetch
        // (the per-item permission isn't persisted through Room). Own items
        // don't rely on this — ownership already grants write.
        private val sharedCanWrite = MutableStateFlow(false)

        // Loading used to be "no Room row yet", which an uncached item whose
        // fetch failed — offline, or a share revoked to a 404 — stayed in for
        // good. The fetch's own outcome ends it.
        private val itemFetch = MutableStateFlow<ItemFetch>(ItemFetch.Pending)

        val uiState: StateFlow<ItemDetailUiState> =
            combine(
                mediaRepository.observe(itemId),
                activeAction,
                errorMessage,
                deleted,
                // The server's user id for this account, from /me: the id an
                // item's owner is given in. The login name isn't one: an email
                // address, or an LDAP login, signs in as a different id.
                combine(sharedCanWrite, itemFetch, accountPrefs.currentUserIdFlow, ::Triple),
            ) { item, action, err, isDeleted, (canWriteShare, fetch, currentUserId) ->
                val itemOwner = item?.userId
                // Fail closed: an item carries an explicit owner only when it
                // reached us via a share, so a known owner we can't positively
                // match to ourselves (e.g. /me not read yet for this account)
                // is treated as shared/read-only rather than granting owner-only
                // Delete/Re-share. A null owner means the server attributed no
                // separate owner — that's our own item.
                val shared =
                    when {
                        item == null -> false
                        itemOwner == null -> false
                        currentUserId == null -> true
                        else -> itemOwner != currentUserId
                    }
                val owner = item != null && !shared
                ItemDetailUiState(
                    itemId = itemId,
                    item = item,
                    isLoading = item == null && !isDeleted && fetch == ItemFetch.Pending,
                    // A cached copy stays on screen when a refresh fails. An own
                    // item loses nothing by it, so the reason is left out.
                    loadError = (fetch as? ItemFetch.Failed)?.reason?.takeIf { item == null || shared },
                    activeAction = action,
                    errorMessage = err,
                    deleted = isDeleted,
                    isShared = shared,
                    isOwner = owner,
                    canWrite = owner || (shared && canWriteShare),
                    sharedByUser = if (shared) itemOwner else null,
                )
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = ItemDetailUiState(itemId = itemId),
            )

        private val onlineSuggestions = MutableStateFlow<List<SuggestionDto>>(emptyList())
        private val onlineSource = MutableStateFlow<String?>(null)

        // The server prices in GBP when no currency is sent, so the user's own
        // currency is captured from /me and passed on every fetch — otherwise a
        // collection ends up with whatever the last client to refresh used.
        // Null until /me has answered; no fetch goes out without it.
        private val marketCurrency = MutableStateFlow<String?>(null)

        /**
         * "More from your crate", derived from the Room cache so it works with
         * no connection, plus the provider row when one was fetched.
         *
         * Ranking rules live in [LocalSimilarity] and mirror the server's
         * scorer, which computes the same row for the web client.
         */
        val recommendations: StateFlow<RecommendationsUiState> =
            combine(
                mediaRepository.observe(itemId).filterNotNull(),
                mediaRepository.observeAll(),
                onlineSuggestions,
                onlineSource,
            ) { item, all, online, source ->
                RecommendationsUiState(
                    local = LocalSimilarity.rank(item, all).map(MediaItem::toSuggestionEntry),
                    online = online.mapIndexed { index, dto -> dto.toSuggestionEntry(index) },
                    onlineSource = source,
                )
            }.flowOn(
                // Ranking tokenises and sorts the whole collection; viewModelScope
                // is Main.immediate, so without this it all runs on the UI thread.
                computeDispatcher,
            ).stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = RecommendationsUiState(),
            )

        /**
         * Fetches the provider row, but only when the user has opted in.
         * Failure is silent by design — offline, or a provider being down,
         * should leave the row absent rather than show an error on a detail
         * screen that is otherwise complete.
         */
        private suspend fun loadOnlineSuggestions() {
            // Reads the mirrored opt-in, which the caller has just refreshed
            // from /me — it is a per-user server setting, and the local mirror
            // can still hold the previous account's answer until it lands.
            if (!settingsRepository.onlineRecommendationsFlow.first()) return
            val result = apiCall { api.getRecommendations(itemId) }
            if (result is ApiResult.Success) {
                onlineSuggestions.value = result.value.online
                onlineSource.value = result.value.onlineSource
            }
        }

        init {
            viewModelScope.launch {
                // The profile comes first: it carries the market currency, and
                // it is what refreshes the locally mirrored per-user settings
                // the two calls below read.
                val me = (loadProfile() as? ApiResult.Success)?.value
                launch { loadOnlineSuggestions() }
                val networkCanWrite = fetchItem()
                if (me != null) runAutoBackgroundFetches(me, networkCanWrite)
            }
        }

        /** Try the fetch again after it failed with nothing cached to show. */
        fun retry() {
            if (itemFetch.value !is ItemFetch.Failed) return
            itemFetch.value = ItemFetch.Pending
            viewModelScope.launch { fetchItem() }
        }

        /**
         * Refresh the item from the server and record how that went. Returns
         * the per-item write permission, which comes only from this fetch —
         * it isn't carried through Room.
         */
        private suspend fun fetchItem(): Boolean {
            val refreshed = mediaRepository.refreshSingle(itemId)
            itemFetch.value =
                when (refreshed) {
                    is ApiResult.Success -> ItemFetch.Done

                    is ApiResult.HttpError -> ItemFetch.Failed(
                        if (refreshed.code == HTTP_NOT_FOUND) UiText.Res(R.string.detail_not_found) else refreshed.toUiText(),
                    )

                    ApiResult.NetworkError -> ItemFetch.Failed(UiText.Res(R.string.error_network))

                    // SessionManager signs out, or asks the Nextcloud Files app
                    // for access again; either way it can be tried again.
                    ApiResult.Unauthorised -> ItemFetch.Failed(UiText.Res(R.string.error_not_authorised))
                }
            val networkCanWrite = (refreshed as? ApiResult.Success)?.value?.canWrite == true
            sharedCanWrite.value = networkCanWrite
            return networkCanWrite
        }

        private suspend fun runAutoBackgroundFetches(
            me: UserProfile,
            networkCanWrite: Boolean,
        ) {
            var item = mediaRepository.observe(itemId).firstOrNull() ?: return

            // Auto enrich/market are writes. Skip them only for read-only
            // shared items; a read/write sharee (or the owner) may run them.
            val shared = item.userId != null && item.userId != me.userId
            if (shared && !networkCanWrite) {
                return
            }

            if (me.autoEnrichOnClick && item.genres.isNullOrBlank() && item.artistBio.isNullOrBlank()) {
                val result = enrichmentRepository.enrich(itemId)
                if (result is ApiResult.Success) item = result.value
            }

            if (me.autoFetchMarketRates && !item.marketValue.isPresent && shouldAutoFetchMarket(item)) {
                enrichmentRepository.fetchMarketValue(itemId, checkNotNull(marketCurrency.value))
            }
        }

        /** Reads /me, and with it the market currency. */
        private suspend fun loadProfile(): ApiResult<UserProfile> {
            val me = settingsRepository.getMe()
            if (me is ApiResult.Success) {
                marketCurrency.value = me.value.marketCurrency?.takeIf { it.isNotBlank() } ?: DEFAULT_MARKET_CURRENCY
            }
            return me
        }

        // Mirrors the NC web app's shouldAutoFetchMarket() — music needs a Discogs ID
        // (the lookup keys on it); game/comic key on the item's title via PriceCharting;
        // book and film have no market-value source.
        private fun shouldAutoFetchMarket(item: MediaItem): Boolean =
            when (item.category) {
                Category.Music -> !item.discogsId.isNullOrBlank()
                Category.Games, Category.Comics -> !item.title.isNullOrBlank()
                else -> false
            }

        fun enrich() {
            run(DetailAction.Enrich) { enrichmentRepository.enrich(itemId) }
        }

        fun stripEnrichment() {
            run(DetailAction.Strip) { enrichmentRepository.stripEnrichment(itemId) }
        }

        fun fetchMarketValue() {
            run(DetailAction.FetchMarketValue) {
                // /me failed when the screen opened: read it now rather than
                // price the item in a currency the user didn't choose.
                if (marketCurrency.value == null) {
                    when (val me = loadProfile()) {
                        is ApiResult.Success -> Unit
                        is ApiResult.HttpError -> return@run me
                        ApiResult.NetworkError -> return@run ApiResult.NetworkError
                        ApiResult.Unauthorised -> return@run ApiResult.Unauthorised
                    }
                }
                enrichmentRepository.fetchMarketValue(itemId, checkNotNull(marketCurrency.value))
            }
        }

        fun delete() {
            viewModelScope.launch {
                activeAction.value = DetailAction.Delete
                errorMessage.value = null
                when (val result = mediaRepository.delete(itemId)) {
                    is ApiResult.Success -> {
                        deleted.value = true
                    }

                    ApiResult.NetworkError -> {
                        errorMessage.value = UiText.Res(R.string.error_network)
                    }

                    is ApiResult.HttpError -> {
                        errorMessage.value = result.toUiText()
                    }

                    // Gone with the session if it ended; said here if it didn't.
                    ApiResult.Unauthorised -> {
                        errorMessage.value = UiText.Res(R.string.error_not_authorised)
                    }
                }
                activeAction.value = null
            }
        }

        fun dismissError() {
            errorMessage.value = null
        }

        private fun run(
            action: DetailAction,
            block: suspend () -> ApiResult<MediaItem>,
        ) {
            viewModelScope.launch {
                activeAction.value = action
                errorMessage.value = null
                when (val result = block()) {
                    is ApiResult.Success -> { /* Repository writes through to Room */ }

                    ApiResult.NetworkError -> {
                        errorMessage.value = UiText.Res(R.string.error_network)
                    }

                    is ApiResult.HttpError -> {
                        errorMessage.value = result.toUiText()
                    }

                    // Gone with the session if it ended; said here if it didn't.
                    ApiResult.Unauthorised -> {
                        errorMessage.value = UiText.Res(R.string.error_not_authorised)
                    }
                }
                activeAction.value = null
            }
        }
    }

/** Fallback currency, matching the server's own default for the endpoint. */
private const val DEFAULT_MARKET_CURRENCY = "GBP"

private const val HTTP_NOT_FOUND = 404

private fun MediaItem.toSuggestionEntry(): SuggestionEntry =
    SuggestionEntry(
        key = "local-$id",
        title = title,
        subtitle = listOfNotNull(artist, year?.toString()).joinToString(" · ").ifBlank { null },
        art = SuggestionArt.Owned(itemId = id, updatedAt = updatedAt, category = category),
        target = SuggestionTarget.Owned(itemId = id),
    )

private fun SuggestionDto.toSuggestionEntry(index: Int): SuggestionEntry =
    SuggestionEntry(
        // Provider rows carry no stable id of their own, and the list is
        // replaced wholesale, so position is the identity.
        key = "online-$index",
        title = title,
        subtitle = listOfNotNull(artist, year?.toString()).joinToString(" · ").ifBlank { null },
        art = SuggestionArt.Remote(thumb ?: artworkUrl),
        target = SuggestionTarget.Provider(suggestion = this),
    )
