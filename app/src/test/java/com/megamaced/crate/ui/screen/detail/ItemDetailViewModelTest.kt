package com.megamaced.crate.ui.screen.detail

import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import com.megamaced.crate.R
import com.megamaced.crate.data.api.ApiResult
import com.megamaced.crate.data.repository.FakeAccountPrefs
import com.megamaced.crate.data.repository.FakeCrateApiService
import com.megamaced.crate.domain.model.Category
import com.megamaced.crate.domain.model.MarketSettings
import com.megamaced.crate.domain.model.MarketValue
import com.megamaced.crate.domain.model.MediaItem
import com.megamaced.crate.domain.model.MediaItemDraft
import com.megamaced.crate.domain.model.PurchasePrice
import com.megamaced.crate.domain.model.RefreshableMarketValues
import com.megamaced.crate.domain.model.Status
import com.megamaced.crate.domain.model.UserProfile
import com.megamaced.crate.domain.repository.EnrichmentRepository
import com.megamaced.crate.domain.repository.MediaRepository
import com.megamaced.crate.domain.repository.MediaRepository.RefreshResult
import com.megamaced.crate.domain.repository.SettingsRepository
import com.megamaced.crate.util.UiText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ItemDetailViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `enrich routes through enrichment repository`() =
        runTest {
            val media = FakeMediaRepository().apply { seed(listOf(item(7))) }
            val enrichment = FakeEnrichmentRepository()
            val vm = newViewModel(media, enrichment, itemId = 7)

            vm.enrich()
            advanceUntilIdle()

            assertEquals(listOf(7L), enrichment.enrichCalls)
        }

    @Test
    fun `delete sets the deleted flag and removes the item`() =
        runTest {
            val media = FakeMediaRepository().apply { seed(listOf(item(7))) }
            val vm = newViewModel(media, FakeEnrichmentRepository(), itemId = 7)

            vm.delete()
            advanceUntilIdle()

            vm.uiState.test {
                var current = awaitItem()
                while (!current.deleted) current = awaitItem()
                assertTrue(current.deleted)
                cancelAndIgnoreRemainingEvents()
            }
            assertEquals(listOf(7L), media.deletedIds)
        }

    @Test
    fun `a delete the server refuses says so and keeps the item`() =
        runTest {
            val media =
                FakeMediaRepository().apply {
                    seed(listOf(item(7)))
                    // OCS 997 in a 200, say: refused without ending the session.
                    deleteOutcomes += ApiResult.Unauthorised
                }
            val vm = newViewModel(media, FakeEnrichmentRepository(), itemId = 7)
            backgroundScope.launch { vm.uiState.collect {} }
            advanceUntilIdle()

            vm.delete()
            advanceUntilIdle()

            val state = vm.uiState.value
            assertEquals(UiText.Res(R.string.error_not_authorised), state.errorMessage)
            assertNull(state.activeAction)
            assertFalse(state.deleted)
            assertEquals(7L, state.item?.id)
        }

    @Test
    fun `an uncached item that cannot be found stops loading and says so`() =
        runTest {
            val vm = newViewModel(FakeMediaRepository(), FakeEnrichmentRepository(), itemId = 7)

            vm.uiState.test {
                var current = awaitItem()
                while (current.isLoading) current = awaitItem()
                assertEquals(null, current.item)
                assertEquals(UiText.Res(R.string.detail_not_found), current.loadError)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `an uncached item that failed offline can be retried`() =
        runTest {
            val media = FakeMediaRepository().apply { refreshOutcomes += ApiResult.NetworkError }
            val vm = newViewModel(media, FakeEnrichmentRepository(), itemId = 7)

            vm.uiState.test {
                var current = awaitItem()
                while (current.loadError == null) current = awaitItem()
                assertFalse(current.isLoading)
                assertEquals(UiText.Res(R.string.error_network), current.loadError)

                // Back online, the item arrives and the error goes.
                media.seed(listOf(item(7)))
                vm.retry()
                while (current.item == null || current.loadError != null) current = awaitItem()
                assertEquals(7L, current.item?.id)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `an item the server refused can be retried`() =
        runTest {
            val media =
                FakeMediaRepository().apply {
                    refreshOutcomes += ApiResult.Unauthorised
                    refreshOutcomes += ApiResult.Success(item(7))
                }
            val vm = newViewModel(media, FakeEnrichmentRepository(), itemId = 7)

            vm.uiState.test {
                var current = awaitItem()
                while (current.loadError == null) current = awaitItem()
                assertFalse(current.isLoading)
                assertEquals(UiText.Res(R.string.error_not_authorised), current.loadError)

                vm.retry()
                while (current.loadError != null) current = awaitItem()
                assertTrue(media.refreshOutcomes.isEmpty())
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `a market value waits for the user's currency instead of guessing one`() =
        runTest {
            val media = FakeMediaRepository().apply { seed(listOf(item(7))) }
            val enrichment = FakeEnrichmentRepository()
            val settings =
                FakeSettingsRepository(currency = "EUR").apply {
                    // Opening the screen, then the first fetch, can't read /me.
                    meOutcomes += ApiResult.NetworkError
                    meOutcomes += ApiResult.NetworkError
                }
            val vm = newViewModel(media, enrichment, itemId = 7, settings = settings)
            backgroundScope.launch { vm.uiState.collect {} }
            advanceUntilIdle()

            vm.fetchMarketValue()
            advanceUntilIdle()
            assertEquals(emptyList<Pair<Long, String>>(), enrichment.marketValueCalls)
            assertEquals(UiText.Res(R.string.error_network), vm.uiState.value.errorMessage)

            vm.fetchMarketValue()
            advanceUntilIdle()
            assertEquals(listOf(7L to "EUR"), enrichment.marketValueCalls)
        }

    @Test
    fun `a cached shared item whose refresh failed offers to try again, and can be edited once it has`() =
        runTest {
            val shared = item(7).copy(userId = "bob")
            val media =
                FakeMediaRepository().apply {
                    seed(listOf(shared))
                    refreshOutcomes += ApiResult.Unauthorised
                    refreshOutcomes += ApiResult.Success(shared.copy(canWrite = true))
                }
            val vm = newViewModel(media, FakeEnrichmentRepository(), itemId = 7, userId = "alice")

            vm.uiState.test {
                var current = awaitItem()
                while (current.loadError == null) current = awaitItem()
                assertEquals(UiText.Res(R.string.error_not_authorised), current.loadError)
                assertEquals(7L, current.item?.id)
                assertFalse(current.canWrite)

                vm.retry()
                while (current.loadError != null || !current.canWrite) current = awaitItem()
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `a market value whose profile the server refuses says so`() =
        runTest {
            val media = FakeMediaRepository().apply { seed(listOf(item(7))) }
            val enrichment = FakeEnrichmentRepository()
            val settings =
                FakeSettingsRepository().apply {
                    meOutcomes += ApiResult.NetworkError
                    // OCS 997 in a 200, say: refused without ending the session.
                    meOutcomes += ApiResult.Unauthorised
                }
            val vm = newViewModel(media, enrichment, itemId = 7, settings = settings)
            backgroundScope.launch { vm.uiState.collect {} }
            advanceUntilIdle()

            vm.fetchMarketValue()
            advanceUntilIdle()

            assertEquals(UiText.Res(R.string.error_not_authorised), vm.uiState.value.errorMessage)
            assertTrue(enrichment.marketValueCalls.isEmpty())
        }

    @Test
    fun `a cached item stays on screen when its refresh fails`() =
        runTest {
            val media =
                FakeMediaRepository().apply {
                    seed(listOf(item(7)))
                    refreshOutcomes += ApiResult.NetworkError
                }
            val vm = newViewModel(media, FakeEnrichmentRepository(), itemId = 7)
            advanceUntilIdle()

            vm.uiState.test {
                var current = awaitItem()
                while (current.item == null) current = awaitItem()
                assertEquals(null, current.loadError)
                assertFalse(current.isLoading)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `an item is ours when its owner is the server's user id for this account`() =
        runTest {
            // Signed in as "alice@example.com", which the server knows as "alice".
            val media = FakeMediaRepository().apply { seed(listOf(item(7).copy(userId = "alice"))) }
            val vm = newViewModel(media, FakeEnrichmentRepository(), itemId = 7, userId = "alice")

            vm.uiState.test {
                var current = awaitItem()
                while (current.item == null) current = awaitItem()
                assertTrue(current.isOwner)
                assertFalse(current.isShared)
                assertEquals(null, current.sharedByUser)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `another user's item is shared`() =
        runTest {
            val media = FakeMediaRepository().apply { seed(listOf(item(7).copy(userId = "bob"))) }
            val vm = newViewModel(media, FakeEnrichmentRepository(), itemId = 7, userId = "alice")

            vm.uiState.test {
                var current = awaitItem()
                while (current.item == null) current = awaitItem()
                assertTrue(current.isShared)
                assertFalse(current.isOwner)
                assertEquals("bob", current.sharedByUser)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `an item counts as shared until the server has named this account`() =
        runTest {
            val media = FakeMediaRepository().apply { seed(listOf(item(7).copy(userId = "alice"))) }
            val accountPrefs = FakeAccountPrefs()
            val vm = newViewModel(media, FakeEnrichmentRepository(), itemId = 7, accountPrefs = accountPrefs)

            vm.uiState.test {
                var current = awaitItem()
                while (current.item == null) current = awaitItem()
                // Fail closed: owner-only actions stay hidden.
                assertTrue(current.isShared)
                assertFalse(current.isOwner)

                accountPrefs.setCurrentUserId("alice")
                while (!current.isOwner) current = awaitItem()
                assertFalse(current.isShared)
                cancelAndIgnoreRemainingEvents()
            }
        }

    private fun newViewModel(
        media: MediaRepository,
        enrichment: EnrichmentRepository,
        itemId: Long,
        userId: String = "test",
        accountPrefs: FakeAccountPrefs = FakeAccountPrefs(userId),
        settings: SettingsRepository = FakeSettingsRepository(),
    ): ItemDetailViewModel =
        ItemDetailViewModel(
            SavedStateHandle(mapOf("itemId" to itemId)),
            media,
            enrichment,
            settings,
            FakeCrateApiService(),
            accountPrefs,
            dispatcher,
        )
}

private class FakeMediaRepository : MediaRepository {
    private val items = MutableStateFlow<List<MediaItem>>(emptyList())
    val deletedIds = mutableListOf<Long>()

    fun seed(value: List<MediaItem>) {
        items.value = value
    }

    override fun observeAll(): Flow<List<MediaItem>> = items

    override fun observeByCategory(
        category: Category,
        status: Status?,
    ): Flow<List<MediaItem>> = items

    override fun observe(id: Long): Flow<MediaItem?> = items.map { it.firstOrNull { row -> row.id == id } }

    override suspend fun refresh(
        category: Category?,
        status: Status?,
        limit: Int,
        offset: Int,
    ): ApiResult<RefreshResult> = ApiResult.Success(RefreshResult(0, limit, offset, 0))

    /** Outcomes refreshSingle gives before falling back to the seeded rows, in order. */
    val refreshOutcomes = ArrayDeque<ApiResult<MediaItem>>()

    override suspend fun refreshSingle(id: Long): ApiResult<MediaItem> {
        refreshOutcomes.removeFirstOrNull()?.let { return it }
        val match = items.value.firstOrNull { it.id == id } ?: return ApiResult.HttpError(404, "missing")
        return ApiResult.Success(match)
    }

    override suspend fun create(draft: MediaItemDraft): ApiResult<MediaItem> = error("not used")

    override suspend fun update(
        id: Long,
        draft: MediaItemDraft,
    ): ApiResult<MediaItem> = error("not used")

    /** Outcomes delete gives before deleting the seeded row, in order. */
    val deleteOutcomes = ArrayDeque<ApiResult<Unit>>()

    override suspend fun delete(id: Long): ApiResult<Unit> {
        deleteOutcomes.removeFirstOrNull()?.let { return it }
        deletedIds += id
        items.value = items.value.filterNot { it.id == id }
        return ApiResult.Success(Unit)
    }

    override suspend fun uploadArtwork(
        id: Long,
        bytes: ByteArray,
        mimeType: String,
    ): ApiResult<Unit> = ApiResult.Success(Unit)

    override suspend fun deleteArtwork(id: Long): ApiResult<Unit> = ApiResult.Success(Unit)

    override suspend fun uploadPhoto(
        id: Long,
        slot: Int,
        bytes: ByteArray,
        mimeType: String,
    ): ApiResult<Unit> = ApiResult.Success(Unit)

    override suspend fun deletePhoto(
        id: Long,
        slot: Int,
    ): ApiResult<Unit> = ApiResult.Success(Unit)

    override suspend fun syncDelta(
        updatedSince: String?,
        lastSeenWipedAt: String?,
    ): ApiResult<MediaRepository.SyncResult> =
        ApiResult.Success(MediaRepository.SyncResult(cursor = updatedSince, wipedAt = lastSeenWipedAt))

    override suspend fun wipeCollection(scopes: List<String>): ApiResult<Unit> = ApiResult.Success(Unit)
}

private class FakeEnrichmentRepository : EnrichmentRepository {
    val enrichCalls = mutableListOf<Long>()
    val stripCalls = mutableListOf<Long>()
    val marketValueCalls = mutableListOf<Pair<Long, String>>()

    override suspend fun enrich(itemId: Long): ApiResult<MediaItem> {
        enrichCalls += itemId
        return ApiResult.Success(item(itemId))
    }

    override suspend fun stripEnrichment(itemId: Long): ApiResult<MediaItem> {
        stripCalls += itemId
        return ApiResult.Success(item(itemId))
    }

    override suspend fun fetchMarketValue(
        itemId: Long,
        currency: String,
    ): ApiResult<MediaItem> {
        marketValueCalls += itemId to currency
        return ApiResult.Success(item(itemId))
    }

    override suspend fun listRefreshableMarketValues(): ApiResult<RefreshableMarketValues> = error("not used")

    override suspend fun listUnenrichedItems(): ApiResult<List<Long>> = ApiResult.Success(emptyList())
}

private fun item(id: Long) =
    MediaItem(
        id = id,
        userId = null,
        title = "Title",
        artist = "Artist",
        format = "LP",
        year = 2020,
        barcode = null,
        notes = null,
        status = Status.Owned,
        category = Category.Music,
        discogsId = null,
        artworkPath = null,
        label = null,
        country = null,
        genres = null,
        tracklist = emptyList(),
        pressingNotes = null,
        discogsArtistId = null,
        artistBio = null,
        artistMembers = emptyList(),
        marketValue = MarketValue(null, null, null, null, null),
        purchasePrice = PurchasePrice(null, null),
        createdAt = null,
        updatedAt = null,
    )

private class FakeSettingsRepository(
    private val currency: String = "GBP",
) : SettingsRepository {
    /** Outcomes getMe gives before answering with the profile, in order. */
    val meOutcomes = ArrayDeque<ApiResult<UserProfile>>()

    override suspend fun getMe(): ApiResult<UserProfile> =
        meOutcomes.removeFirstOrNull() ?: ApiResult.Success(
            UserProfile(
                userId = "test",
                displayName = "Test",
                avatarUrl = null,
                hasDiscogsToken = false,
                marketCurrency = currency,
                autoFetchMarketRates = false,
                autoEnrichOnClick = false,
                autoEnrichOnImport = false,
                hiddenCategories = emptySet(),
                onlineRecommendations = false,
                crateVersion = "0.4.2",
            ),
        )

    override suspend fun hasDiscogsToken() = ApiResult.Success(false)

    override suspend fun setDiscogsToken(token: String) = ApiResult.Success(Unit)

    override suspend fun hasTmdbToken() = ApiResult.Success(false)

    override suspend fun setTmdbToken(token: String) = ApiResult.Success(Unit)

    override suspend fun hasRawgKey() = ApiResult.Success(false)

    override suspend fun setRawgKey(key: String) = ApiResult.Success(Unit)

    override suspend fun hasComicVineKey() = ApiResult.Success(false)

    override suspend fun setComicVineKey(key: String) = ApiResult.Success(Unit)

    override suspend fun hasPriceChartingToken() = ApiResult.Success(false)

    override suspend fun setPriceChartingToken(token: String) = ApiResult.Success(Unit)

    override suspend fun getMarketSettings() = ApiResult.Success(MarketSettings(false, "GBP"))

    override suspend fun setMarketSettings(settings: MarketSettings) = ApiResult.Success(Unit)

    override suspend fun getCurrencies() = ApiResult.Success(listOf("GBP", "USD", "EUR"))

    override val hiddenCategoriesFlow: kotlinx.coroutines.flow.Flow<Set<com.megamaced.crate.domain.model.Category>> =
        kotlinx.coroutines.flow.flowOf(emptySet())

    override suspend fun setHiddenCategories(categories: Set<com.megamaced.crate.domain.model.Category>) = ApiResult.Success(Unit)

    // Off, so the ViewModel never reaches for the online row in these tests.
    override val onlineRecommendationsFlow: kotlinx.coroutines.flow.Flow<Boolean> =
        kotlinx.coroutines.flow.flowOf(false)

    override suspend fun setOnlineRecommendations(enabled: Boolean) = ApiResult.Success(Unit)
}
