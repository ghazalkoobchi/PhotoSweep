package com.duplioclean.app.auth

/** Describes the Firebase account currently available to the app. */
sealed interface AuthState {
    data object Loading : AuthState
    data object Anonymous : AuthState
    data class Google(val email: String?) : AuthState
    data class Email(val email: String?) : AuthState
    data object SignedOut : AuthState
    data class Error(val cause: Throwable) : AuthState {
        val isNetworkError: Boolean
            get() = cause is com.google.firebase.FirebaseNetworkException ||
                cause is java.io.IOException
    }
}
