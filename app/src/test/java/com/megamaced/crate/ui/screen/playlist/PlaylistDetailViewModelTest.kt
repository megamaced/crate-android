package com.megamaced.crate.ui.screen.playlist

import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import com.megamaced.crate.data.api.ApiResult
import com.megamaced.crate.data.repository.FakeAccountPrefs
import com.megamaced.crate.domain.model.MediaItem
import com.megamaced.crate.domain.model.Playlist
import com.megamaced.crate.domain.repository.MediaRepository
import com.megamaced.crate.domain.repository.PlaylistRepository
import com.megamaced.crate.testing.unimplemented
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistDetailViewModelTest {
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
    fun `a playlist is ours when its owner is the server's user id for this account`() =
        runTest {
            // Signed in as "alice@example.com", which the server knows as "alice".
            val vm = viewModel(playlist(owner = "alice"), FakeAccountPrefs("alice"))

            vm.uiState.test {
                var current = awaitItem()
                while (current.playlist == null) current = awaitItem()
                assertTrue(current.isOwner)
                assertTrue(current.canWrite)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `another user's playlist is not ours, and nor is one before the user id is known`() =
        runTest {
            val accountPrefs = FakeAccountPrefs()
            val vm = viewModel(playlist(owner = "bob"), accountPrefs)

            vm.uiState.test {
                var current = awaitItem()
                while (current.playlist == null) current = awaitItem()
                assertFalse(current.isOwner)

                accountPrefs.setCurrentUserId("alice")
                this@runTest.advanceUntilIdle()
                assertFalse(vm.uiState.value.isOwner)
                cancelAndIgnoreRemainingEvents()
            }
        }

    private fun viewModel(
        playlist: Playlist,
        accountPrefs: FakeAccountPrefs,
    ) = PlaylistDetailViewModel(
        SavedStateHandle(mapOf("playlistId" to playlist.id)),
        object : PlaylistRepository by unimplemented<PlaylistRepository>() {
            override fun observe(id: Long): Flow<Playlist?> = flowOf(playlist)

            // The read-only share it would be: no write permission.
            override suspend fun refresh(id: Long): ApiResult<Playlist> = ApiResult.Success(playlist)
        },
        object : MediaRepository by unimplemented<MediaRepository>() {
            override fun observeAll(): Flow<List<MediaItem>> = flowOf(emptyList())
        },
        accountPrefs,
        dispatcher,
    )

    private fun playlist(owner: String) =
        Playlist(
            id = 3,
            name = "Mix",
            userId = owner,
            items = emptyList(),
            createdAt = null,
            updatedAt = null,
        )
}
