package com.kaushalya.interrupter.ui.auth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kaushalya.interrupter.data.AuthRepository
import com.kaushalya.interrupter.data.AuthResponse
import com.kaushalya.interrupter.data.ParentSummary
import com.kaushalya.interrupter.data.ProfileKid
import com.kaushalya.interrupter.data.SessionManager
import com.kaushalya.interrupter.data.UnauthorizedException
import com.kaushalya.interrupter.data.ValidationResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * FEAT-1798743398176: JVM (Robolectric) mirror of the instrumented AuthViewModelTest and
 * SessionManagerTest cases for parent identity and startup session retention, so the fast
 * gate on main runs them without a device.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ParentSessionPersistenceTest {

    private class FakeRepo(private val validate: Result<ValidationResponse>) : AuthRepository() {
        override suspend fun validateSession(): Result<ValidationResponse> = validate
    }

    private lateinit var ctx: Context
    private lateinit var sessionManager: SessionManager
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("auth_session", Context.MODE_PRIVATE).edit().clear().apply()
        sessionManager = SessionManager(ctx)
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /**
     * AccountDataGuard and KidProfileRepository hop to Dispatchers.IO, which the test
     * scheduler does not control, so wait (bounded) until the ViewModel work settles.
     */
    private fun awaitIdle(dispatcher: kotlinx.coroutines.test.TestDispatcher, done: () -> Boolean = { true }) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            dispatcher.scheduler.advanceUntilIdle()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (done()) {
                Thread.sleep(50)
                dispatcher.scheduler.advanceUntilIdle()
                if (done()) return
            }
            Thread.sleep(20)
        }
    }

    private fun stored() = SessionManager(ctx)

    @Test
    fun handleAuthResponse_saves_parent_id_and_name_across_instances() = runTest(dispatcher) {
        val vm = AuthViewModel(sessionManager, ctx)
        vm.handleAuthResponse(
            AuthResponse(sessionId = "session-from-signin", loginId = "testuser", parentName = "Parent", parentId = "parent-1", accountId = "acc-1")
        )
        awaitIdle(dispatcher) { vm.authState.value !is AuthState.Idle && vm.authState.value !is AuthState.Loading }

        assertTrue(vm.authState.value is AuthState.Success)
        val sm2 = stored()
        assertEquals("session-from-signin", sm2.sessionId)
        assertEquals("testuser", sm2.loginId)
        assertEquals("Parent", sm2.parentName)
        assertEquals("parent-1", sm2.parentId)
    }

    @Test
    fun parent_identity_survives_child_profile_refresh() = runTest(dispatcher) {
        val vm = AuthViewModel(sessionManager, ctx)
        vm.handleAuthResponse(AuthResponse(sessionId = "s", loginId = "p@test", accountId = "acc-2", parentId = "parent-2", parentName = "Asha"))
        awaitIdle(dispatcher) { vm.authState.value !is AuthState.Idle && vm.authState.value !is AuthState.Loading }

        sessionManager.updateProfile { copy(kids = listOf(ProfileKid(id = "kid-1", name = "Kid 1", gender = null))) }

        val sm2 = stored()
        assertEquals("parent-2", sm2.parentId)
        assertEquals("Asha", sm2.parentName)
        assertEquals(1, sm2.profile.kids.size)
    }

    @Test
    fun handleParentSelection_saves_selected_parent_across_instances() = runTest(dispatcher) {
        val vm = AuthViewModel(sessionManager, ctx)
        vm.handleAuthResponse(
            AuthResponse(
                sessionId = "shared-session", loginId = "family@test", accountId = "acc-family",
                requiresParentSelection = true,
                parents = listOf(ParentSummary("p-mom", "Mom"), ParentSummary("p-dad", "Dad"))
            )
        )
        awaitIdle(dispatcher) { vm.authState.value is AuthState.ParentSelectionRequired }
        assertTrue(vm.authState.value is AuthState.ParentSelectionRequired)

        vm.handleParentSelection("p-dad", "Dad")
        awaitIdle(dispatcher) { vm.authState.value is AuthState.Success }

        assertTrue(vm.authState.value is AuthState.Success)
        val sm2 = stored()
        assertEquals("shared-session", sm2.sessionId)
        assertEquals("p-dad", sm2.parentId)
        assertEquals("Dad", sm2.parentName)
        assertEquals("acc-family", sm2.profile.account)
        assertEquals(2, sm2.profile.parents.size)
    }

    @Test
    fun response_without_parent_fields_does_not_keep_previous_parent() = runTest(dispatcher) {
        sessionManager.sessionId = "old-session"
        sessionManager.parentId = "old-parent"
        sessionManager.parentName = "Old Parent"

        val vm = AuthViewModel(sessionManager, ctx)
        vm.handleAuthResponse(AuthResponse(sessionId = "guest-jwt", accountId = "guest-acc"))
        awaitIdle(dispatcher) { vm.authState.value !is AuthState.Idle && vm.authState.value !is AuthState.Loading }

        val sm2 = stored()
        assertEquals("guest-jwt", sm2.sessionId)
        assertNull(sm2.parentId)
        assertNull(sm2.parentName)
    }

    @Test
    fun switching_accounts_replaces_previous_parent_identity() = runTest(dispatcher) {
        val vm = AuthViewModel(sessionManager, ctx)
        vm.handleAuthResponse(AuthResponse(sessionId = "s-a", loginId = "a@test", accountId = "acc-a", parentId = "p-a", parentName = "Parent A"))
        awaitIdle(dispatcher) { vm.authState.value !is AuthState.Idle && vm.authState.value !is AuthState.Loading }
        vm.handleAuthResponse(AuthResponse(sessionId = "s-b", loginId = "b@test", accountId = "acc-b", parentId = "p-b", parentName = "Parent B"))
        awaitIdle(dispatcher) { vm.authState.value !is AuthState.Idle && vm.authState.value !is AuthState.Loading }

        val sm2 = stored()
        assertEquals("s-b", sm2.sessionId)
        assertEquals("p-b", sm2.parentId)
        assertEquals("Parent B", sm2.parentName)
    }

    @Test
    fun response_without_session_id_shows_error() = runTest(dispatcher) {
        val vm = AuthViewModel(sessionManager, ctx)
        vm.handleAuthResponse(AuthResponse(loginId = "nobody", parentId = "p-x", parentName = "X"))
        awaitIdle(dispatcher) { vm.authState.value !is AuthState.Idle && vm.authState.value !is AuthState.Loading }

        val state = vm.authState.value
        assertTrue(state is AuthState.Error)
        assertEquals("No session ID returned", (state as AuthState.Error).message)
        assertNull(stored().sessionId)
    }

    @Test
    fun startup_valid_false_keeps_stored_session() = runTest(dispatcher) {
        sessionManager.sessionId = "stored-session"
        val vm = AuthViewModel(sessionManager, ctx, FakeRepo(Result.success(ValidationResponse(valid = false))))
        vm.checkExistingSession()
        awaitIdle(dispatcher) { !vm.isCheckingSession.value }

        assertTrue(vm.authState.value is AuthState.Success)
        assertEquals("stored-session", stored().sessionId)
        assertFalse(vm.isCheckingSession.value)
    }

    @Test
    fun startup_token_rejected_keeps_stored_session() = runTest(dispatcher) {
        sessionManager.sessionId = "expired-session"
        val vm = AuthViewModel(sessionManager, ctx, FakeRepo(Result.failure(UnauthorizedException("Session expired"))))
        vm.checkExistingSession()
        awaitIdle(dispatcher) { !vm.isCheckingSession.value }

        assertTrue(vm.authState.value is AuthState.Success)
        assertEquals("expired-session", stored().sessionId)
        assertFalse(vm.isCheckingSession.value)
    }

    @Test
    fun guest_flag_with_session_id_persists_and_is_logged_in() {
        val sm1 = SessionManager(ctx)
        sm1.sessionId = "guest-test-session"
        sm1.isGuest = true
        assertTrue(sm1.isLoggedIn())

        val sm2 = stored()
        assertTrue(sm2.isGuest)
        assertEquals("guest-test-session", sm2.sessionId)
        assertTrue(sm2.isLoggedIn())
    }

    @Test
    fun guest_flag_without_session_id_is_not_logged_in() {
        val sm1 = SessionManager(ctx)
        sm1.isGuest = true
        assertTrue(sm1.isGuest)
        assertFalse(sm1.isLoggedIn())
        assertFalse(stored().isLoggedIn())
    }
}
