package com.kaushalya.interrupter

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kaushalya.interrupter.data.AuthResponse
import com.kaushalya.interrupter.data.ClaimGuestDataResponse
import com.kaushalya.interrupter.data.SessionManager
import com.kaushalya.interrupter.data.UnauthorizedException
import com.kaushalya.interrupter.data.ValidationResponse
import com.kaushalya.interrupter.ui.auth.AuthState
import com.kaushalya.interrupter.ui.auth.AuthViewModel
import com.kaushalya.interrupter.ui.auth.GuestSignUpState
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class AuthViewModelTest {

    private lateinit var sessionManager: SessionManager
    private lateinit var ctx: android.content.Context
    private val testDispatcher = StandardTestDispatcher()
    private val viewModels = mutableListOf<AuthViewModel>()
    private val viewModelStore = ViewModelStore()

    private fun createViewModel(sessions: SessionManager, context: android.content.Context,
                                repository: com.kaushalya.interrupter.data.AuthRepository =
                                    com.kaushalya.interrupter.data.AuthRepository()): AuthViewModel {
        val created = AuthViewModel(sessions, context, repository)
        viewModels.add(created)
        viewModelStore.put("auth-${viewModels.size}", created)
        return created
    }

    // IO work runs outside the virtual scheduler. Do not advance virtual time through
    // AuthViewModel's infinite offline retry loop; wait only for the initial operations.
    // Cancel ViewModels before runTest exits, because runTest advances remaining
    // virtual-time work, including the product's repeating offline retry loop.
    private fun authTest(block: suspend kotlinx.coroutines.test.TestScope.() -> Unit) =
        runTest(testDispatcher) {
            try {
                block()
            } finally {
                cleanupViewModels()
            }
        }

    private fun cleanupViewModels() {
        sessionManager.isOfflineMode = false
        viewModelStore.clear()
        testDispatcher.scheduler.runCurrent()
    }

    private fun settleAuthWork() {
        val scheduler = testDispatcher.scheduler
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
        while (true) {
            scheduler.runCurrent()
            val pending = viewModels.any { vm ->
                val active = vm.viewModelScope.coroutineContext[Job]?.children
                    ?.count { it.isActive } ?: 0
                if (sessionManager.isOfflineMode) active > 1 else active > 0
            }
            if (!pending || System.nanoTime() >= deadline) break
            Thread.sleep(10)
        }
        scheduler.runCurrent()
    }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        ctx.getSharedPreferences("auth_session", android.content.Context.MODE_PRIVATE).edit().clear().apply()
        sessionManager = SessionManager(ctx)
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        try {
            sessionManager.isOfflineMode = false
            viewModelStore.clear()
            testDispatcher.scheduler.runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun checkExistingSession_returns_Success_when_session_stored() = authTest {
        sessionManager.sessionId = "stored-session"

        val vm = createViewModel(sessionManager, ctx, FakeAuthRepository(
            validateResult = Result.success(ValidationResponse(valid = true))
        ))
        vm.checkExistingSession()
        settleAuthWork()

        assertTrue(vm.authState.value is AuthState.Success)
        assertEquals("stored-session", (vm.authState.value as AuthState.Success).sessionId)
    }

    @Test
    fun checkExistingSession_returns_Success_when_valid_field_absent() = authTest {
        sessionManager.sessionId = "stored-session"

        val vm = createViewModel(sessionManager, ctx, FakeAuthRepository(
            validateResult = Result.success(ValidationResponse(valid = null))
        ))
        vm.checkExistingSession()
        settleAuthWork()

        assertTrue(vm.authState.value is AuthState.Success)
    }

    @Test
    fun checkExistingSession_keeps_session_when_valid_explicitly_false() = authTest {
        sessionManager.sessionId = "stored-session"

        val vm = createViewModel(sessionManager, ctx, FakeAuthRepository(
            validateResult = Result.success(ValidationResponse(valid = false))
        ))
        vm.checkExistingSession()
        settleAuthWork()

        // 2026-09-05 ADR: startup validation failure keeps the local session.
        assertTrue(vm.authState.value is AuthState.Success)
        assertEquals("stored-session", (vm.authState.value as AuthState.Success).sessionId)
        assertEquals("stored-session", sessionManager.sessionId)
        assertEquals("stored-session", SessionManager(ctx).sessionId)
        assertFalse(vm.isCheckingSession.value)
    }

    @Test
    fun checkExistingSession_returns_Success_on_ConnectException() = authTest {
        sessionManager.sessionId = "stored-session"

        val vm = createViewModel(sessionManager, ctx, FakeAuthRepository(
            validateResult = Result.failure(ConnectException("Connection refused"))
        ))
        vm.checkExistingSession()
        settleAuthWork()

        assertTrue(vm.authState.value is AuthState.Success)
        assertEquals("stored-session", sessionManager.sessionId)
    }

    @Test
    fun checkExistingSession_keeps_session_when_token_rejected() = authTest {
        sessionManager.sessionId = "expired-session"

        val vm = createViewModel(sessionManager, ctx, FakeAuthRepository(
            validateResult = Result.failure(UnauthorizedException("Session expired"))
        ))
        vm.checkExistingSession()
        settleAuthWork()

        // 2026-09-05 ADR: a 401/403 from startup validation keeps the local session.
        assertTrue(vm.authState.value is AuthState.Success)
        assertEquals("expired-session", (vm.authState.value as AuthState.Success).sessionId)
        assertEquals("expired-session", sessionManager.sessionId)
        assertEquals("expired-session", SessionManager(ctx).sessionId)
        assertFalse(vm.isCheckingSession.value)
    }

    @Test
    fun checkExistingSession_returns_Success_on_SocketTimeout() = authTest {
        sessionManager.sessionId = "stored-session"

        val vm = createViewModel(sessionManager, ctx, FakeAuthRepository(
            validateResult = Result.failure(SocketTimeoutException("timeout"))
        ))
        vm.checkExistingSession()
        settleAuthWork()

        assertTrue(vm.authState.value is AuthState.Success)
    }

    @Test
    fun checkExistingSession_returns_Success_on_UnknownHost() = authTest {
        sessionManager.sessionId = "stored-session"

        val vm = createViewModel(sessionManager, ctx, FakeAuthRepository(
            validateResult = Result.failure(UnknownHostException("no such host"))
        ))
        vm.checkExistingSession()
        settleAuthWork()

        assertTrue(vm.authState.value is AuthState.Success)
    }

    @Test
    fun checkExistingSession_returns_Success_on_non_network_error() = authTest {
        sessionManager.sessionId = "stored-session"

        val vm = createViewModel(sessionManager, ctx, FakeAuthRepository(
            validateResult = Result.failure(Exception("Some other error"))
        ))
        vm.checkExistingSession()
        settleAuthWork()

        assertTrue(vm.authState.value is AuthState.Success)
        assertEquals("stored-session", sessionManager.sessionId)
    }

    @Test
    fun checkExistingSession_skips_validation_for_guest() = authTest {
        sessionManager.sessionId = "guest"
        sessionManager.isGuest = true

        val vm = createViewModel(sessionManager, ctx, FakeAuthRepository(
            validateResult = Result.failure(Exception("should not be called"))
        ))
        vm.checkExistingSession()
        settleAuthWork()

        assertTrue(vm.authState.value is AuthState.Success)
        assertEquals("guest", (vm.authState.value as AuthState.Success).sessionId)
    }

    @Test
    fun checkExistingSession_shows_welcome_when_no_session() = authTest {
        sessionManager.clear()

        val vm = createViewModel(sessionManager, ctx)
        vm.checkExistingSession()
        settleAuthWork()

        assertTrue(vm.authState.value is AuthState.Idle)
    }

    @Test
    fun guestLogout_clears_guest_session_but_keeps_carousel_and_local_data() = authTest {
        sessionManager.sessionId = "guest-session"
        sessionManager.isGuest = true
        sessionManager.hasSeenCarousel = true

        val vm = createViewModel(sessionManager, ctx)
        vm.guestLogout()
        settleAuthWork()

        assertNull(sessionManager.sessionId)
        assertFalse(sessionManager.isGuest)
        assertTrue(sessionManager.hasSeenCarousel)
        assertTrue(vm.authState.value is AuthState.Idle)
    }

    @Test
    fun signUpFromGuest_migrates_guest_data_and_switches_to_new_account() = authTest {
        sessionManager.sessionId = "guest-session"
        sessionManager.isGuest = true

        val vm = createViewModel(sessionManager, ctx, FakeAuthRepository(
            signUpResult = Result.success(
                AuthResponse(
                    sessionId = "new-account-session",
                    loginId = "newuser@test.test",
                    accountId = "acc-42",
                    parentName = "New User"
                )
            ),
            claimResult = Result.success(
                ClaimGuestDataResponse(success = true, resultsMoved = 3)
            )
        ))
        vm.signUpFromGuest("newuser@test.test", "password123", "New User")
        settleAuthWork()

        val state = vm.guestSignUpState.value
        assertTrue("expected Success but was $state", state is GuestSignUpState.Success)
        assertEquals(true, (state as GuestSignUpState.Success).migrated)

        // Session now owns the new account and guest mode is off.
        assertEquals("new-account-session", sessionManager.sessionId)
        assertEquals("acc-42", sessionManager.accountId)
        assertFalse(sessionManager.isGuest)
        assertTrue(vm.authState.value is AuthState.Success)
    }

    @Test
    fun signUpFromGuest_still_completes_when_migration_fails() = authTest {
        sessionManager.sessionId = "guest-session"
        sessionManager.isGuest = true

        val vm = createViewModel(sessionManager, ctx, FakeAuthRepository(
            signUpResult = Result.success(
                AuthResponse(
                    sessionId = "new-account-session",
                    loginId = "newuser@test.test",
                    accountId = "acc-42"
                )
            ),
            claimResult = Result.failure(Exception("backend down"))
        ))
        vm.signUpFromGuest("newuser@test.test", "password123", "New User")
        settleAuthWork()

        val state = vm.guestSignUpState.value
        assertTrue("expected Success but was $state", state is GuestSignUpState.Success)
        assertEquals(false, (state as GuestSignUpState.Success).migrated)
        assertEquals("new-account-session", sessionManager.sessionId)
        assertFalse(sessionManager.isGuest)
    }

    @Test
    fun signUpFromGuest_surfaces_error_when_sign_up_fails() = authTest {
        sessionManager.sessionId = "guest-session"
        sessionManager.isGuest = true

        val vm = createViewModel(sessionManager, ctx, FakeAuthRepository(
            signUpResult = Result.failure(Exception("Email already registered"))
        ))
        vm.signUpFromGuest("taken@test.test", "password123", "Parent")
        settleAuthWork()

        assertTrue(vm.guestSignUpState.value is GuestSignUpState.Error)
        // The guest session is untouched when sign-up fails.
        assertTrue(sessionManager.isGuest)
        assertEquals("guest-session", sessionManager.sessionId)
    }

    @Test
    fun handleAuthResponse_saves_session_to_prefs_across_instances() = authTest {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        sessionManager.sessionId = null

        val vm = createViewModel(sessionManager, ctx)
        vm.handleAuthResponse(
            com.kaushalya.interrupter.data.AuthResponse(
                sessionId = "session-from-signin",
                loginId = "testuser",
                parentName = "Parent",
                parentId = "parent-1",
                accountId = "acc-1"
            )
        )
        settleAuthWork()

        assertTrue(vm.authState.value is AuthState.Success)
        assertEquals("session-from-signin", sessionManager.sessionId)

        val sm2 = SessionManager(ctx)
        assertEquals("session-from-signin", sm2.sessionId)
        assertEquals("testuser", sm2.loginId)
        assertEquals("Parent", sm2.parentName)
        assertEquals("parent-1", sm2.parentId)
    }

    @Test
    fun handleAuthResponse_parent_identity_survives_child_profile_refresh() = authTest {
        val vm = createViewModel(sessionManager, ctx)
        vm.handleAuthResponse(
            AuthResponse(
                sessionId = "session-signup",
                loginId = "parent@test.test",
                accountId = "acc-2",
                parentId = "parent-2",
                parentName = "Asha"
            )
        )
        settleAuthWork()

        // Same profile write KidProfileRepository.refreshProfileKids() performs.
        sessionManager.updateProfile {
            copy(kids = listOf(com.kaushalya.interrupter.data.ProfileKid(id = "kid-1", name = "Kid 1", gender = null)))
        }

        val sm2 = SessionManager(ctx)
        assertEquals("parent-2", sm2.parentId)
        assertEquals("Asha", sm2.parentName)
        assertEquals(1, sm2.profile.kids.size)
    }

    @Test
    fun handleParentSelection_saves_selected_parent_across_instances() = authTest {
        val vm = createViewModel(sessionManager, ctx)
        vm.handleAuthResponse(
            AuthResponse(
                sessionId = "shared-session",
                loginId = "family@test.test",
                accountId = "acc-family",
                requiresParentSelection = true,
                parents = listOf(
                    com.kaushalya.interrupter.data.ParentSummary("p-mom", "Mom"),
                    com.kaushalya.interrupter.data.ParentSummary("p-dad", "Dad")
                )
            )
        )
        settleAuthWork()
        assertTrue(vm.authState.value is AuthState.ParentSelectionRequired)

        vm.handleParentSelection("p-dad", "Dad")
        settleAuthWork()

        assertTrue(vm.authState.value is AuthState.Success)
        assertEquals("shared-session", (vm.authState.value as AuthState.Success).sessionId)
        val sm2 = SessionManager(ctx)
        assertEquals("shared-session", sm2.sessionId)
        assertEquals("p-dad", sm2.parentId)
        assertEquals("Dad", sm2.parentName)
        assertEquals("acc-family", sm2.profile.account)
        assertEquals(2, sm2.profile.parents.size)
    }

    @Test
    fun handleAuthResponse_without_parent_fields_does_not_keep_previous_parent() = authTest {
        sessionManager.sessionId = "old-session"
        sessionManager.parentId = "old-parent"
        sessionManager.parentName = "Old Parent"

        val vm = createViewModel(sessionManager, ctx)
        vm.handleAuthResponse(
            AuthResponse(sessionId = "guest-jwt", accountId = "guest-acc")
        )
        settleAuthWork()

        val sm2 = SessionManager(ctx)
        assertEquals("guest-jwt", sm2.sessionId)
        assertNull(sm2.parentId)
        assertNull(sm2.parentName)
    }

    @Test
    fun switching_accounts_replaces_previous_parent_identity() = authTest {
        val vm = createViewModel(sessionManager, ctx)
        vm.handleAuthResponse(
            AuthResponse(sessionId = "s-a", loginId = "a@test.test", accountId = "acc-a", parentId = "p-a", parentName = "Parent A")
        )
        settleAuthWork()
        vm.handleAuthResponse(
            AuthResponse(sessionId = "s-b", loginId = "b@test.test", accountId = "acc-b", parentId = "p-b", parentName = "Parent B")
        )
        settleAuthWork()

        val sm2 = SessionManager(ctx)
        assertEquals("s-b", sm2.sessionId)
        assertEquals("p-b", sm2.parentId)
        assertEquals("Parent B", sm2.parentName)
    }

    @Test
    fun handleAuthResponse_without_session_id_shows_error() = authTest {
        val vm = createViewModel(sessionManager, ctx)
        vm.handleAuthResponse(AuthResponse(loginId = "nobody", parentId = "p-x", parentName = "X"))
        settleAuthWork()

        val state = vm.authState.value
        assertTrue(state is AuthState.Error)
        assertEquals("No session ID returned", (state as AuthState.Error).message)
        assertNull(SessionManager(ctx).sessionId)
    }

}
