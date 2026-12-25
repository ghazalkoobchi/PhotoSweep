package com.duplioclean.app.auth

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import java.io.Closeable

/** Owns the Firebase Auth session lifecycle used by the account menu. */
class AuthRepository(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private var auth: FirebaseAuth? = null
    private var authListener: FirebaseAuth.AuthStateListener? = null
    private var stateListener: ((AuthState) -> Unit)? = null
    private var anonymousSignInInProgress = false
    private var closed = false

    /** Starts observing Firebase and creates a guest session when no user exists. */
    fun start(onStateChanged: (AuthState) -> Unit) {
        stateListener = onStateChanged
        emit(AuthState.Loading)

        val firebaseAuth = try {
            val firebaseApp = try {
                FirebaseApp.getInstance()
            } catch (_: IllegalStateException) {
                FirebaseApp.initializeApp(appContext)
            } ?: error("Firebase options were not found.")
            FirebaseAuth.getInstance(firebaseApp)
        } catch (error: Exception) {
            emit(AuthState.Error(error))
            return
        }

        auth = firebaseAuth
        val listener = FirebaseAuth.AuthStateListener { currentAuth ->
            val user = currentAuth.currentUser
            if (user == null) {
                emit(AuthState.SignedOut)
                signInAsGuestIfNeeded(currentAuth)
            } else {
                anonymousSignInInProgress = false
                emit(user.toAuthState())
            }
        }
        authListener = listener
        firebaseAuth.addAuthStateListener(listener)
    }

    /** Retries guest sign-in after a temporary network or Firebase error. */
    fun retry() {
        val firebaseAuth = auth
        if (firebaseAuth == null) {
            stateListener?.let(::start)
            return
        }
        emit(AuthState.Loading)
        firebaseAuth.currentUser?.let { user ->
            emit(user.toAuthState())
        } ?: signInAsGuestIfNeeded(firebaseAuth)
    }

    private fun signInAsGuestIfNeeded(firebaseAuth: FirebaseAuth) {
        if (closed || anonymousSignInInProgress || firebaseAuth.currentUser != null) return

        anonymousSignInInProgress = true
        firebaseAuth.signInAnonymously()
            .addOnSuccessListener { result ->
                anonymousSignInInProgress = false
                result.user?.let { emit(it.toAuthState()) } ?: emit(AuthState.SignedOut)
            }
            .addOnFailureListener { error ->
                anonymousSignInInProgress = false
                emit(AuthState.Error(error))
            }
    }

    private fun FirebaseUser.toAuthState(): AuthState = when {
        isAnonymous -> AuthState.Anonymous
        providerData.any { it.providerId == GoogleAuthProvider.PROVIDER_ID } -> AuthState.Google
        providerData.any { it.providerId == "password" } -> AuthState.Email
        else -> AuthState.SignedOut
    }

    private fun emit(state: AuthState) {
        if (!closed) stateListener?.invoke(state)
    }

    override fun close() {
        closed = true
        authListener?.let { listener -> auth?.removeAuthStateListener(listener) }
        authListener = null
        auth = null
        stateListener = null
    }
}
