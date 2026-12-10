package com.lifelink.app.feature.auth

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.lifelink.app.core.auth.AuthCallbackKind
import com.lifelink.app.core.auth.AuthResult
import com.lifelink.app.core.auth.AuthSession
import com.lifelink.app.core.auth.PushRegistrationRevocationException
import com.lifelink.app.core.auth.SupabaseAuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface AuthState {
    data object Loading : AuthState
    data object SignedOut : AuthState
    data object SessionExpired : AuthState
    data class SignedIn(val session: AuthSession, val emailChangePending: Boolean = false) : AuthState
    data object EmailConfirmationRequired : AuthState
    data class PhoneVerificationRequired(
        val phone: String,
        val displayName: String,
        val codeSent: Boolean = false,
        val message: String? = null,
        val isError: Boolean = false,
    ) : AuthState
    data object EmailChangePending : AuthState
    data class PasswordResetReady(val email: String?, val accessToken: String) : AuthState
    data object PasswordResetComplete : AuthState
    data class Message(val text: String, val isError: Boolean = false) : AuthState
    data class Error(val message: String) : AuthState
}

class AuthViewModel(private val repository: SupabaseAuthRepository) : ViewModel() {
    private val _state = MutableStateFlow<AuthState>(AuthState.Loading)
    val state: StateFlow<AuthState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            repository.session.collect { session ->
                // A recovery callback takes priority over a previously persisted session.
                // Otherwise opening a reset link while already signed in immediately
                // routes to the app shell before the user can choose a new password.
                if (
                    _state.value !is AuthState.PasswordResetReady &&
                    _state.value !is AuthState.PasswordResetComplete &&
                    _state.value != AuthState.EmailChangePending
                ) {
                    val emailChangePending = (_state.value as? AuthState.SignedIn)?.emailChangePending == true
                    _state.value =
                        when {
                            session == null -> AuthState.SignedOut
                            session.phoneVerificationRequired && !session.phoneVerified ->
                                AuthState.PhoneVerificationRequired(session.phone, session.displayName)
                            else -> AuthState.SignedIn(session, emailChangePending)
                        }
                }
            }
        }
        viewModelScope.launch {
            repository.sessionExpired.collect { expired ->
                if (expired) _state.value = AuthState.SessionExpired
            }
        }
    }

    fun signIn(email: String, password: String) = authenticate { repository.signIn(email, password) }
    fun signUp(displayName: String, phone: String, email: String, password: String) =
        authenticate { repository.signUp(displayName, phone, email, password) }

    fun sendPhoneVerification(phone: String) {
        viewModelScope.launch {
            val displayName = repository.session.value?.displayName.orEmpty()
            _state.value = AuthState.Loading
            repository.requestPhoneVerification(phone)
                .onSuccess {
                    _state.value = AuthState.PhoneVerificationRequired(
                        phone = phone.trim(),
                        displayName = displayName,
                        codeSent = true,
                        message = "Supabase accepted the SMS request. Delivery is not guaranteed; check your number and try the code.",
                    )
                }
                .onFailure {
                    _state.value = AuthState.PhoneVerificationRequired(
                        phone = phone.trim(),
                        displayName = displayName,
                        message = it.message ?: "The phone verification code could not be requested.",
                        isError = true,
                    )
                }
        }
    }

    fun verifyPhone(phone: String, code: String) {
        viewModelScope.launch {
            val displayName = repository.session.value?.displayName.orEmpty()
            _state.value = AuthState.Loading
            repository.verifyPhone(phone, code)
                .onSuccess { session -> _state.value = AuthState.SignedIn(session) }
                .onFailure {
                    _state.value = AuthState.PhoneVerificationRequired(
                        phone = phone.trim(),
                        displayName = displayName,
                        codeSent = true,
                        message = it.message ?: "The phone number could not be verified.",
                        isError = true,
                    )
                }
        }
    }
    fun signOut() {
        viewModelScope.launch {
            repository.signOut().onFailure { error ->
                val message = if (error is PushRegistrationRevocationException) {
                    "You are signed out, but this device notification registration could not be revoked."
                } else {
                    "You are signed out on this device, but LifeLink could not confirm " +
                        "server-side session revocation. Reconnect and sign in again."
                }
                _state.value = AuthState.Message(message, isError = true)
            }
        }
    }
    fun requestPasswordReset(email: String) = runNeutralRecovery { repository.requestPasswordReset(email) }
    fun resendConfirmation(email: String) = runRecovery(email) { repository.resendConfirmation(email) }
    fun handleAuthCallback(uri: Uri?) {
        if (uri == null) return
        repository.parseAuthCallback(uri)
            .onSuccess { callback ->
                when (callback.kind) {
                    AuthCallbackKind.RECOVERY -> {
                        _state.value = AuthState.PasswordResetReady(callback.email, callback.accessToken)
                    }
                    AuthCallbackKind.EMAIL_CHANGE_PENDING -> {
                        val session = repository.session.value
                        _state.value = when {
                            session == null -> AuthState.EmailChangePending
                            session.phoneVerificationRequired && !session.phoneVerified ->
                                AuthState.PhoneVerificationRequired(session.phone, session.displayName)
                            else -> AuthState.SignedIn(session, emailChangePending = true)
                        }
                    }
                    AuthCallbackKind.CONFIRMATION, AuthCallbackKind.EMAIL_CHANGE -> {
                        viewModelScope.launch {
                            _state.value = AuthState.Loading
                            repository.completeEmailConfirmation(callback)
                                .onSuccess { session ->
                                    _state.value = if (session.phoneVerificationRequired && !session.phoneVerified) {
                                        AuthState.PhoneVerificationRequired(session.phone, session.displayName)
                                    } else {
                                        AuthState.SignedIn(session)
                                    }
                                }
                                .onFailure {
                                    _state.value =
                                        AuthState.Message(
                                            it.message ?: "Account confirmation could not be completed. Please sign in.",
                                            true,
                                        )
                                }
                        }
                    }
                }
            }
            .onFailure { _state.value = AuthState.Message(it.message ?: "Authentication link could not be confirmed.", true) }
    }
    fun updatePassword(accessToken: String, password: String) {
        viewModelScope.launch {
            _state.value = AuthState.Loading
            repository.updatePassword(accessToken, password)
                .onSuccess { _state.value = AuthState.PasswordResetComplete }
                .onFailure { _state.value = AuthState.Message(it.message ?: "Password could not be updated.", true) }
        }
    }

    private fun runRecovery(email: String, action: suspend () -> Result<Unit>) {
        viewModelScope.launch {
            _state.value = AuthState.Loading
            action().onSuccess {
                _state.value = AuthState.Message(
                    "Supabase accepted the resend request. Email delivery is not confirmed; check your inbox and spam folder before retrying.",
                )
            }.onFailure {
                _state.value = AuthState.Message(
                    it.message ?: "The confirmation email request could not be accepted. Please try again later.",
                    true,
                )
            }
        }
    }

    /**
     * Password recovery must not reveal whether an email is registered. The same
     * neutral confirmation is shown whether or not the address exists, so the
     * flow cannot be used to enumerate accounts. A genuine failure still surfaces
     * a generic retry message that says nothing about the account.
     */
    private fun runNeutralRecovery(action: suspend () -> Result<Unit>) {
        viewModelScope.launch {
            _state.value = AuthState.Loading
            action()
                .onSuccess {
                    _state.value = AuthState.Message(
                        "If that email has a LifeLink account, check your inbox for a reset link. If none arrives, try again later.",
                    )
                }
                .onFailure {
                    // Keep account existence private while making a real delivery/API
                    // failure distinguishable from a successful request.
                    _state.value = AuthState.Message(
                        "We could not send the reset link right now. Check your connection and try again.",
                        isError = true,
                    )
                }
        }
    }

    private fun authenticate(action: suspend () -> Result<AuthResult>) {
        viewModelScope.launch {
            _state.value = AuthState.Loading
            action().onSuccess { result ->
                _state.value = when (result) {
                    is AuthResult.SignedIn -> AuthState.SignedIn(result.session)
                    AuthResult.EmailConfirmationRequired -> AuthState.EmailConfirmationRequired
                    is AuthResult.PhoneVerificationRequired ->
                        AuthState.PhoneVerificationRequired(result.session.phone, result.session.displayName)
                }
            }.onFailure { _state.value = AuthState.Error(it.message ?: "Authentication failed") }
        }
    }
}

class AuthViewModelFactory(private val repository: SupabaseAuthRepository) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = AuthViewModel(repository) as T
}
