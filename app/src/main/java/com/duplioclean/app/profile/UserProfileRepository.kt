package com.duplioclean.app.profile

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore

/** Creates or refreshes the current user's non-sensitive profile in Firestore. */
class UserProfileRepository(context: Context) {
    private val appContext = context.applicationContext
    private val firestore: FirebaseFirestore? = runCatching {
        val app = try {
            FirebaseApp.getInstance()
        } catch (_: IllegalStateException) {
            FirebaseApp.initializeApp(appContext)
        }
        if (app == null) null else FirebaseFirestore.getInstance(app)
    }.getOrNull()
    private val auth: FirebaseAuth? = runCatching {
        FirebaseAuth.getInstance(FirebaseApp.getInstance())
    }.getOrNull()

    val currentUserId: String?
        get() = auth?.currentUser?.uid

    /**
     * Upserts the authenticated user's profile transactionally. Existing creation time is
     * preserved, and unchanged auth data produces no Firestore write.
     */
    fun synchronizeCurrentUser(callback: (ProfileSyncResult) -> Unit) {
        val user = auth?.currentUser
        val database = firestore
        if (user == null) {
            callback(ProfileSyncResult.Failure(IllegalStateException("No authenticated user is available.")))
            return
        }
        if (database == null) {
            callback(ProfileSyncResult.Failure(IllegalStateException("Firebase Firestore is unavailable.")))
            return
        }

        val reference = database.collection(USERS_COLLECTION).document(user.uid)
        val profileFields = user.profileFields()
        database.runTransaction { transaction ->
            val snapshot = transaction.get(reference)
            if (!snapshot.exists()) {
                transaction.set(
                    reference,
                    profileFields + mapOf(
                        CREATED_AT_FIELD to FieldValue.serverTimestamp(),
                        UPDATED_AT_FIELD to FieldValue.serverTimestamp()
                    )
                )
                user.toProfile(createdAt = null, updatedAt = null)
            } else {
                // Missing provider fields must not erase data already stored in the profile.
                val fieldsToSync = profileFields.filter { (field, value) ->
                    field == UID_FIELD || field == ACCOUNT_TYPE_FIELD || value != null || !snapshot.contains(field)
                }
                val changed = fieldsToSync.any { (field, value) -> snapshot.get(field) != value }
                if (changed) {
                    transaction.update(
                        reference,
                        fieldsToSync + (UPDATED_AT_FIELD to FieldValue.serverTimestamp())
                    )
                }
                snapshot.toProfile(user, updatedAtWillChange = changed)
            }
        }.addOnSuccessListener { profile ->
            if (auth.currentUser?.uid == profile.uid) {
                callback(ProfileSyncResult.Success(profile))
            }
        }.addOnFailureListener { error ->
            callback(ProfileSyncResult.Failure(error))
        }
    }

    private fun FirebaseUser.profileFields(): Map<String, Any?> = mapOf(
        UID_FIELD to uid,
        DISPLAY_NAME_FIELD to displayName.trimmedOrNull(),
        EMAIL_FIELD to email.trimmedOrNull(),
        PHOTO_URL_FIELD to photoUrl?.toString()?.trimmedOrNull(),
        ACCOUNT_TYPE_FIELD to accountType()
    )

    private fun FirebaseUser.toProfile(createdAt: com.google.firebase.Timestamp?, updatedAt: com.google.firebase.Timestamp?) =
        UserProfile(
            uid = uid,
            displayName = displayName.trimmedOrNull(),
            email = email.trimmedOrNull(),
            photoUrl = photoUrl?.toString()?.trimmedOrNull(),
            accountType = accountType(),
            createdAt = createdAt,
            updatedAt = updatedAt
        )

    private fun DocumentSnapshot.toProfile(user: FirebaseUser, updatedAtWillChange: Boolean): UserProfile =
        UserProfile(
            uid = getString(UID_FIELD) ?: user.uid,
            displayName = user.displayName.trimmedOrNull() ?: getString(DISPLAY_NAME_FIELD),
            email = user.email.trimmedOrNull() ?: getString(EMAIL_FIELD),
            photoUrl = user.photoUrl?.toString()?.trimmedOrNull() ?: getString(PHOTO_URL_FIELD),
            accountType = user.accountType(),
            createdAt = getTimestamp(CREATED_AT_FIELD),
            updatedAt = if (updatedAtWillChange) null else getTimestamp(UPDATED_AT_FIELD)
        )

    private fun FirebaseUser.accountType(): String = when {
        isAnonymous -> ACCOUNT_TYPE_ANONYMOUS
        providerData.any { it.providerId == GoogleAuthProvider.PROVIDER_ID } -> ACCOUNT_TYPE_GOOGLE
        providerData.any { it.providerId == EMAIL_PROVIDER_ID } -> ACCOUNT_TYPE_EMAIL
        else -> ACCOUNT_TYPE_EMAIL
    }

    private fun String?.trimmedOrNull(): String? = this?.trim()?.takeIf(String::isNotEmpty)

    private companion object {
        const val USERS_COLLECTION = "users"
        const val UID_FIELD = "uid"
        const val DISPLAY_NAME_FIELD = "displayName"
        const val EMAIL_FIELD = "email"
        const val PHOTO_URL_FIELD = "photoUrl"
        const val ACCOUNT_TYPE_FIELD = "accountType"
        const val CREATED_AT_FIELD = "createdAt"
        const val UPDATED_AT_FIELD = "updatedAt"
        const val ACCOUNT_TYPE_ANONYMOUS = "anonymous"
        const val ACCOUNT_TYPE_GOOGLE = "google"
        const val ACCOUNT_TYPE_EMAIL = "email"
        const val EMAIL_PROVIDER_ID = "password"
    }
}
