package com.duplioclean.app.auth

import android.app.Activity
import android.content.Context
import android.os.CancellationSignal
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CredentialManagerCallback
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.exceptions.ClearCredentialException
import androidx.core.content.ContextCompat
import com.duplioclean.app.R
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.AuthCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import java.io.Closeable
import java.util.concurrent.Executor

/** Owns Firebase Authentication and Credential Manager operations for the account UI. */
class AuthRepository(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val credentialManager by lazy { CredentialManager.create(appContext) }
    private val mainExecutor: Executor = ContextCompat.getMainExecutor(appContext)
    private var auth: FirebaseAuth? = null
    private var authListener: FirebaseAuth.AuthStateListener? = null
    private var stateListener: ((AuthState) -> Unit)? = null
    private var anonymousSignInInProgress = false
    private var operationInProgress = false
    private var pendingCredentialRequest: CancellationSignal? = null
    private var closed = false

    /** Restores the persisted Firebase session or starts an anonymous guest session. */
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

    /** Retries guest sign-in after a temporary network or Firebase failure. */
    fun retryGuestSignIn() {
        val firebaseAuth = auth
        if (firebaseAuth == null) {
            stateListener?.let(::start)
            return
        }
        emit(AuthState.Loading)
        firebaseAuth.currentUser?.let { emit(it.toAuthState()) }
            ?: signInAsGuestIfNeeded(firebaseAuth)
    }

    fun registerWithEmail(
        email: String,
        password: String,
        completion: (AuthOperationResult) -> Unit
    ) {
        val normalizedEmail = email.trim()
        if (!isValidEmail(normalizedEmail)) {
            completion(AuthOperationResult.Failure(AuthInputException(AuthInputException.Input.EMAIL)))
            return
        }
        if (password.length < MIN_PASSWORD_LENGTH) {
            completion(AuthOperationResult.Failure(AuthInputException(AuthInputException.Input.PASSWORD)))
            return
        }

        beginOperation(completion) { firebaseAuth ->
            val credential = com.google.firebase.auth.EmailAuthProvider.getCredential(normalizedEmail, password)
            val currentUser = firebaseAuth.currentUser
            val task = if (currentUser?.isAnonymous == true) {
                currentUser.linkWithCredential(credential)
            } else {
                firebaseAuth.createUserWithEmailAndPassword(normalizedEmail, password)
            }
            task.addOnSuccessListener { result -> finishOperation(AuthOperationResult.Success, result.user) }
                .addOnFailureListener { error -> finishOperation(error.toOperationFailure()) }
        }
    }

    fun signInWithEmail(
        email: String,
        password: String,
        completion: (AuthOperationResult) -> Unit
    ) {
        val normalizedEmail = email.trim()
        if (!isValidEmail(normalizedEmail)) {
            completion(AuthOperationResult.Failure(AuthInputException(AuthInputException.Input.EMAIL)))
            return
        }
        if (password.isBlank()) {
            completion(AuthOperationResult.Failure(AuthInputException(AuthInputException.Input.PASSWORD)))
            return
        }

        beginOperation(completion) { firebaseAuth ->
            firebaseAuth.signInWithEmailAndPassword(normalizedEmail, password)
                .addOnSuccessListener { result -> finishOperation(AuthOperationResult.Success, result.user) }
                .addOnFailureListener { error -> finishOperation(error.toOperationFailure()) }
        }
    }

    fun sendPasswordReset(
        email: String,
        completion: (AuthOperationResult) -> Unit
    ) {
        val normalizedEmail = email.trim()
        if (!isValidEmail(normalizedEmail)) {
            completion(AuthOperationResult.Failure(AuthInputException(AuthInputException.Input.EMAIL)))
            return
        }

        beginOperation(completion) { firebaseAuth ->
            firebaseAuth.sendPasswordResetEmail(normalizedEmail)
                .addOnSuccessListener { finishOperation(AuthOperationResult.Success, firebaseAuth.currentUser) }
                .addOnFailureListener { error -> finishOperation(error.toOperationFailure()) }
        }
    }

    /** Shows Credential Manager and links the Google credential when the current user is anonymous. */
    fun signInWithGoogle(
        activity: Activity,
        linkAnonymousUser: Boolean = true,
        completion: (AuthOperationResult) -> Unit
    ) {
        val firebaseAuth = auth
        if (firebaseAuth == null) {
            completion(AuthOperationResult.Failure(IllegalStateException("Firebase Auth is unavailable.")))
            return
        }
        if (!beginOperation(completion)) return

        requestGoogleCredential(activity, authorizedAccountsOnly = true) { response, error ->
            if (error != null) {
                if (error is NoCredentialException && !closed) {
                    requestGoogleCredential(activity, authorizedAccountsOnly = false) { fallback, fallbackError ->
                        handleGoogleCredentialResponse(firebaseAuth, fallback, fallbackError, linkAnonymousUser)
                    }
                } else {
                    finishOperation(error.toOperationFailure())
                }
            } else {
                handleGoogleCredentialResponse(firebaseAuth, response, null, linkAnonymousUser)
            }
        }
    }

    /** Signs out a registered account, then the auth listener creates a fresh guest session. */
    fun signOutToGuest(completion: (AuthOperationResult) -> Unit) {
        val firebaseAuth = auth
        if (firebaseAuth == null || firebaseAuth.currentUser == null) {
            completion(AuthOperationResult.Failure(IllegalStateException("No signed-in account is available.")))
            return
        }
        if (!beginOperation(completion)) return

        val request = ClearCredentialStateRequest()
        val cancellationSignal = CancellationSignal()
        pendingCredentialRequest = cancellationSignal
        try {
            credentialManager.clearCredentialStateAsync(
                request,
                cancellationSignal,
                mainExecutor,
                object : CredentialManagerCallback<Void?, ClearCredentialException> {
                    override fun onResult(result: Void?) = completeSignOut(firebaseAuth)
                    override fun onError(e: ClearCredentialException) = completeSignOut(firebaseAuth)
                }
            )
        } catch (_: Exception) {
            completeSignOut(firebaseAuth)
        }
    }

    private fun requestGoogleCredential(
        activity: Activity,
        authorizedAccountsOnly: Boolean,
        completion: (GetCredentialResponse?, Throwable?) -> Unit
    ) {
        if (closed || activity.isFinishing || activity.isDestroyed) {
            finishOperation(AuthOperationResult.Cancelled)
            return
        }

        try {
            val googleIdOption = GetGoogleIdOption.Builder()
                .setServerClientId(appContext.getString(R.string.default_web_client_id))
                .setFilterByAuthorizedAccounts(authorizedAccountsOnly)
                .setAutoSelectEnabled(false)
                .build()
            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()
            val cancellationSignal = CancellationSignal()
            pendingCredentialRequest = cancellationSignal
            credentialManager.getCredentialAsync(
                activity,
                request,
                cancellationSignal,
                mainExecutor,
                object : CredentialManagerCallback<GetCredentialResponse, GetCredentialException> {
                    override fun onResult(result: GetCredentialResponse) {
                        pendingCredentialRequest = null
                        completion(result, null)
                    }

                    override fun onError(e: GetCredentialException) {
                        pendingCredentialRequest = null
                        completion(null, e)
                    }
                }
            )
        } catch (error: Exception) {
            pendingCredentialRequest = null
            completion(null, error)
        }
    }

    private fun handleGoogleCredentialResponse(
        firebaseAuth: FirebaseAuth,
        response: GetCredentialResponse?,
        error: Throwable?,
        linkAnonymousUser: Boolean
    ) {
        if (error != null) {
            finishOperation(error.toOperationFailure())
            return
        }

        val customCredential = response?.credential as? CustomCredential
        if (customCredential == null || customCredential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
            finishOperation(AuthOperationResult.Failure(IllegalStateException("Google did not return an ID token.")))
            return
        }

        val googleCredential = try {
            val googleIdToken = GoogleIdTokenCredential.createFrom(customCredential.data)
            GoogleAuthProvider.getCredential(googleIdToken.idToken, null)
        } catch (error: GoogleIdTokenParsingException) {
            finishOperation(AuthOperationResult.Failure(error))
            return
        }
        authenticateWithCredential(firebaseAuth, googleCredential, linkAnonymousUser)
    }

    private fun authenticateWithCredential(
        firebaseAuth: FirebaseAuth,
        credential: AuthCredential,
        linkAnonymousUser: Boolean
    ) {
        val currentUser = firebaseAuth.currentUser
        val task = if (linkAnonymousUser && currentUser?.isAnonymous == true) {
            currentUser.linkWithCredential(credential)
        } else {
            firebaseAuth.signInWithCredential(credential)
        }
        task.addOnSuccessListener { result -> finishOperation(AuthOperationResult.Success, result.user) }
            .addOnFailureListener { error -> finishOperation(error.toOperationFailure()) }
    }

    private fun completeSignOut(firebaseAuth: FirebaseAuth) {
        pendingCredentialRequest = null
        firebaseAuth.signOut()
        operationInProgress = false
        emit(AuthState.SignedOut)
        signInAsGuestIfNeeded(firebaseAuth)
        finishCompletion(AuthOperationResult.Success)
    }

    private fun beginOperation(completion: (AuthOperationResult) -> Unit): Boolean {
        val firebaseAuth = auth
        if (firebaseAuth == null) {
            completion(AuthOperationResult.Failure(IllegalStateException("Firebase Auth is unavailable.")))
            return false
        }
        if (closed || operationInProgress) {
            completion(AuthOperationResult.Busy)
            return false
        }
        operationInProgress = true
        operationCompletion = completion
        emit(AuthState.Loading)
        return true
    }

    private var operationCompletion: ((AuthOperationResult) -> Unit)? = null

    private fun beginOperation(
        completion: (AuthOperationResult) -> Unit,
        operation: (FirebaseAuth) -> Unit
    ) {
        if (beginOperation(completion)) {
            try {
                operation(auth ?: error("Firebase Auth is unavailable."))
            } catch (error: Exception) {
                finishOperation(error.toOperationFailure())
            }
        }
    }

    private fun finishOperation(result: AuthOperationResult, user: FirebaseUser? = auth?.currentUser) {
        pendingCredentialRequest = null
        operationInProgress = false
        user?.let { emit(it.toAuthState()) } ?: emit(AuthState.SignedOut)
        finishCompletion(result)
    }

    private fun finishCompletion(result: AuthOperationResult) {
        val completion = operationCompletion
        operationCompletion = null
        completion?.invoke(result)
    }

    private fun signInAsGuestIfNeeded(firebaseAuth: FirebaseAuth) {
        if (closed || operationInProgress || anonymousSignInInProgress || firebaseAuth.currentUser != null) return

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
        providerData.any { it.providerId == GoogleAuthProvider.PROVIDER_ID } -> AuthState.Google(email)
        providerData.any { it.providerId == "password" } -> AuthState.Email(email)
        else -> AuthState.SignedOut
    }

    private fun Throwable.toOperationFailure(): AuthOperationResult = when (this) {
        is GetCredentialCancellationException -> AuthOperationResult.Cancelled
        is NoCredentialException -> AuthOperationResult.NoCredential
        is FirebaseAuthUserCollisionException -> AuthOperationResult.CredentialAlreadyInUse
        else -> AuthOperationResult.Failure(this)
    }

    private fun isValidEmail(email: String): Boolean =
        android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches()

    private fun emit(state: AuthState) {
        if (!closed) stateListener?.invoke(state)
    }

    override fun close() {
        closed = true
        pendingCredentialRequest?.cancel()
        pendingCredentialRequest = null
        authListener?.let { listener -> auth?.removeAuthStateListener(listener) }
        authListener = null
        auth = null
        stateListener = null
        operationCompletion = null
    }

    private companion object {
        const val MIN_PASSWORD_LENGTH = 6
    }
}

sealed interface AuthOperationResult {
    data object Success : AuthOperationResult
    data object Cancelled : AuthOperationResult
    data object Busy : AuthOperationResult
    data object NoCredential : AuthOperationResult
    data object CredentialAlreadyInUse : AuthOperationResult
    data class Failure(val cause: Throwable) : AuthOperationResult
}

internal class AuthInputException(val input: Input) : IllegalArgumentException() {
    enum class Input { EMAIL, PASSWORD }
}
