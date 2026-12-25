# DuplioClean

[![Build Android APK](https://github.com/ghazalkoobchi/PhotoSweep/actions/workflows/build-apk.yml/badge.svg)](https://github.com/ghazalkoobchi/PhotoSweep/actions/workflows/build-apk.yml)

**DuplioClean** is an offline Android app for finding exact duplicate files, duplicate photos, and visually similar photos. Scanning and comparison run on the device; personal files and photos are not uploaded to a DuplioClean server.

> DuplioClean is an independent project. Its Android package ID is `com.duplioclean.app`. This package identity is distinct from earlier `com.photosweep.app` builds, so Android treats it as a separate app rather than an in-place update.

## Features

- Scan images indexed by Android MediaStore, review exact duplicates and visually similar photos in separate sections, and select items before deletion.
- Preview photos full screen and mark a suggested best image in each group. The suggestion is a heuristic; the user decides what to keep.
- Scan recognized documents and safe downloads for exact duplicate files. Results are shown in one flat list, sorted by size by default, with an option to sort by modification date.
- Open a file with an installed Android app and confirm deletions before removing selected items.
- Choose English (default), Persian, or Spanish from the language control.
- Follow user-started scans in the app and Android's foreground notification. Android may still stop background work under system resource restrictions.

## How matching works

### Photos

1. DuplioClean queries image metadata from MediaStore, including the content URI, dimensions, file size, and capture or modification time.
2. It creates a small image fingerprint and calculates SHA-256 from the image bytes. Identical SHA-256 values are classified as exact duplicates.
3. Images that are not exact duplicates are compared with perceptual hashes (dHash, average hash, and pHash), aspect ratio, and capture-time distance. Matching images are placed in visually similar groups.
4. Groups are ordered by the newest capture time in each group. A quality score based on sharpness, exposure, contrast, resolution, and colorfulness suggests an image to keep; it is not an AI judgment.

Visual similarity is a heuristic. Different images can look alike, and edited or recompressed copies may not be byte-for-byte duplicates. Review selections before deleting.

### Files

DuplioClean filters for recognized document types and a safe allowlist of common downloads. It excludes hidden paths, Android paths, and executable or installable file types. Files with different sizes cannot be exact duplicates, so size is used as a quick pre-filter. Files with matching sizes are hashed with SHA-256; only matching hashes are reported as exact duplicates. The file list itself is not grouped, but each row reports how many identical copies were found.

## Privacy and Android permissions

- Photo scanning uses Android's MediaStore and requires photo access. Android can limit access to selected photos if the user grants partial access.
- File scanning requests Android's special **All files access** permission so DuplioClean can inspect eligible files in shared storage. App-private directories are not accessible, and DuplioClean deliberately skips hidden paths and all `Android` directories.
- Deleting photos uses Android's user-confirmed MediaStore deletion flow. File deletion is limited to the selected eligible files.
- File opening uses a `FileProvider` URI and grants read access to the chosen viewer. DuplioClean does not send files to a server.

These permissions are sensitive and can be restricted by app stores. Google Play requires a declaration and approval when an app requests `MANAGE_EXTERNAL_STORAGE`; apps targeting Android 13+ that request `READ_MEDIA_IMAGES` must also justify why the system photo picker is insufficient. Reviewers assess whether narrower platform APIs can support the core feature, so store approval is not guaranteed. See [Google Play's All files access policy](https://support.google.com/googleplay/android-developer/answer/10467955) and [photo and video permission guidance](https://support.google.com/googleplay/android-developer/answer/16558241).

## Account profiles and quota roadmap

Firebase Authentication supports guest, Google, and email accounts. Firestore stores a small profile at `users/{uid}`:

| Field | Type | Purpose |
| --- | --- | --- |
| `uid` | string | Firebase Authentication user ID; also the document ID. |
| `displayName` | string or `null` | Name supplied by the authentication provider. |
| `email` | string or `null` | Email supplied by the authentication provider. |
| `photoUrl` | string or `null` | Profile image URL supplied by the provider. |
| `accountType` | `anonymous`, `google`, or `email` | Current Firebase authentication provider type. |
| `createdAt` | timestamp | Server time when the profile was first created. |
| `updatedAt` | timestamp | Server time of the latest profile change. |

The app creates a profile on a user's first authenticated session and updates it when provider information changes. Linking a guest account preserves its Firebase UID and updates the same document. Passwords and authentication tokens are never written to Firestore. The rules in [`firestore.rules`](firestore.rules) let a signed-in user read and update only their own profile, preserve `createdAt`, and deny client access to nested quota and subscription data.

Before profile sync can succeed, create a **Cloud Firestore database** for the Firebase project (Firebase Console → **Build → Firestore Database → Create database**) and publish the contents of `firestore.rules` from the database's **Rules** tab. Choose the production mode and a suitable database location; the published rules deliberately deny access until profile-specific requests satisfy their checks.

Quota enforcement is **not implemented**. The intended future document is `users/{uid}/quota/current`:

| Field | Future meaning |
| --- | --- |
| `plan` | `free` or `premium`. |
| `periodStartedAt` / `periodEndsAt` | Trusted server timestamps; the first period starts at the user's first quota activation and lasts 30 days. |
| `photoLimit` / `fileLimit` | Free plan limits: 20 photos and 10 files. Premium has no normal deletion quota. |
| `photosDeleted` / `filesDeleted` | Successfully deleted item counts for the active period. Failed or cancelled deletions do not count. |
| `updatedAt` | Trusted server timestamp for the latest quota update. |

Android does not create or update this authoritative document. A trusted backend must enforce the limits and validate store purchases. Firebase Authentication alone does not verify payments: Google Play, Bazaar, and Myket purchases must be validated by a trusted server before a license is granted.

## Project structure

| File | Responsibility |
| --- | --- |
| `MainActivity.kt` | Main screen, photo scanning and similarity grouping, selection, preview, deletion, and file-list interactions. |
| `DuplicateFileScanner.kt` | Eligible-file filtering, size pre-filtering, SHA-256 comparison, and duplicate-count results. |
| `GalleryScanService.kt` | Foreground notification and progress updates for user-started scans. |
| `AppLocale.kt` | Persisting and applying the selected app language. |
| `auth/AuthRepository.kt` and `auth/AuthState.kt` | Firebase Authentication state and sign-in operations. |
| `profile/UserProfileRepository.kt` and `profile/UserProfile.kt` | Idempotent synchronization of public account profile fields with Firestore. |
| `firestore.rules` | Owner-only profile access and server-only nested data. |
| `app/src/main/res/values*/strings.xml` | Localized UI strings for Persian, English, and Spanish. |
| `.github/workflows/build-apk.yml` | GitHub Actions workflow for building a debug APK. |

## Build

### Build locally

Requirements: JDK 17, Android SDK Platform 35, Android Build Tools 35.0.0, and Gradle 8.9.

```shell
gradle --no-daemon :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

### Build with GitHub Actions

1. Push a commit to `main` or `master`, or start **Build Android APK** manually from the repository's **Actions** tab.
2. Open the successful workflow run and download the `DuplioClean-debug-APK` artifact.
3. Extract the archive and install `app-debug.apk` on an Android device.

The Actions artifact is a **debug APK for testing**, not a Play Store release. A store release needs a release signing setup and the store's required package format and declarations.

## Versioning and signing

The current app version is **1.7** (`versionCode` **8**). Android accepts an in-place update only when the package ID matches, the signing certificate matches, and the new `versionCode` is higher.

The workflow accepts `ANDROID_KEYSTORE_BASE64` as a GitHub Actions repository secret to reuse a signing keystore for debug builds. Without that secret, each clean runner creates a temporary debug key; APKs built on different runs may not install as updates over one another. Never commit a keystore, upload it as an Actions artifact, or store it in an Actions cache.

For Google Play, use Play App Signing and a dedicated upload key. Do not use the debug key as a production signing key. Keep the private upload key backed up securely and store it only in GitHub Actions secrets. See [Android app signing](https://developer.android.com/studio/publish/app-signing).

> **Public repository security:** older workflow runs may still contain the former `Duplio-SIGNING-KEY-PRIVATE` artifact, and the former workflow cached a debug keystore. Delete those old artifacts and caches in GitHub before sharing the repository. Treat the key from those runs as compromised; do not use it for a store release. If an installed APK was signed with that key, moving those users to a different signing key may require a one-time uninstall and reinstall.

## Contributing

Issues and pull requests are welcome. Please describe the Android version and steps to reproduce when reporting a bug. Do not include personal photos, private files, signing keys, or credentials in issues, pull requests, or build artifacts.

## License

No license has been added yet. Until the project owner chooses one, the source is publicly readable but reuse and redistribution are not granted by this repository.

---

## معرفی فارسی

**DuplioClean** یک اپ اندرویدی آفلاین برای پیدا کردن عکس‌های تکراری، عکس‌های مشابه و فایل‌های تکراری است. پردازش روی گوشی انجام می‌شود و فایل‌ها یا عکس‌های شخصی به سرور DuplioClean فرستاده نمی‌شوند.

- عکس‌های یکسان با SHA-256 و عکس‌های مشابه با هش تصویری، نسبت ابعاد و فاصلهٔ زمانی تقریبی تشخیص داده می‌شوند.
- فایل‌های مجاز ابتدا بر اساس اندازه و سپس با SHA-256 مقایسه می‌شوند. فقط فایل‌هایی که محتوای بایتی یکسان دارند تکراری محسوب می‌شوند.
- فایل‌های نصبی و اجرایی، مسیرهای پنهان و پوشه‌های Android بررسی نمی‌شوند. فهرست فایل‌ها بدون گروه‌بندی نمایشی است و پیش‌فرض از بزرگ‌ترین به کوچک‌ترین مرتب می‌شود.
- زبان‌های برنامه انگلیسی (پیش‌فرض)، فارسی و اسپانیایی هستند.

APK ساخته‌شده با GitHub Actions نسخهٔ آزمایشی است و برای انتشار در فروشگاه‌ها باید امضای انتشار، قالب بسته و مجوزهای موردنیاز هر فروشگاه جداگانه آماده شوند. مجوز «دسترسی به همهٔ فایل‌ها» حساس است و ممکن است نیازمند بررسی و تأیید فروشگاه باشد.
