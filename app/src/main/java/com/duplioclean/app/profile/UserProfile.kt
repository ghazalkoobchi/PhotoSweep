package com.duplioclean.app.profile

import com.google.firebase.Timestamp

/** Public profile fields synchronized from the signed-in Firebase Authentication user. */
data class UserProfile(
    val uid: String,
    val displayName: String?,
    val email: String?,
    val photoUrl: String?,
    val accountType: String,
    val createdAt: Timestamp?,
    val updatedAt: Timestamp?
)

sealed interface ProfileSyncResult {
    data class Success(val profile: UserProfile) : ProfileSyncResult
    data class Failure(val cause: Throwable) : ProfileSyncResult
}
