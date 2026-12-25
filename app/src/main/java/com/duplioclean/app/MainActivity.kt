package com.duplioclean.app

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.PopupMenu
import android.widget.TextView
import android.text.format.Formatter
import android.text.InputType
import android.webkit.MimeTypeMap
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.duplioclean.app.auth.AuthRepository
import com.duplioclean.app.auth.AuthOperationResult
import com.duplioclean.app.auth.AuthInputException
import com.duplioclean.app.auth.AuthState
import com.duplioclean.app.profile.ProfileSyncResult
import com.duplioclean.app.profile.UserProfile
import com.duplioclean.app.profile.UserProfileRepository
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.security.MessageDigest
import java.io.File
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {
    private val ink = 0xFF173831.toInt()
    private val supporting = 0xFF52645E.toInt()
    private val brandGreen = 0xFF167A63.toInt()
    private val pageColor = 0xFFF4F6F5.toInt()
    data class Photo(
        val uri: Uri,
        val name: String,
        val dateSeconds: Long,
        val modifiedSeconds: Long,
        val bytes: Long,
        val width: Int,
        val height: Int,
        val sha256: String,
        val hash: Long,
        val averageHash: Long,
        val pHash: Long,
        val quality: Double
    )
    data class PhotoGroup(val photos: List<Photo>)
    data class Results(val duplicates: List<PhotoGroup>, val similar: List<PhotoGroup>)
    private data class Meta(val uri: Uri, val name: String, val date: Long, val modified: Long, val bytes: Long, val width: Int, val height: Int)
    private sealed class FileRow {
        data class Heading(val label: String, val section: Boolean) : FileRow()
        data class Item(val file: ScannedFile) : FileRow()
    }
    private sealed class Row {
        data class Heading(val label: String, val section: Boolean) : Row()
        data class Cell(val photo: Photo, val recommended: Boolean) : Row()
    }

    private val scanControl = Executors.newSingleThreadExecutor()
    private val scanPool = Executors.newFixedThreadPool(4)
    private val imagePool = Executors.newFixedThreadPool(3)
    private lateinit var status: TextView
    private lateinit var scanButton: Button
    private lateinit var scanProgress: ProgressBar
    private lateinit var deleteButton: Button
    private lateinit var selectionLabel: TextView
    private lateinit var duplicateTab: Button
    private lateinit var similarTab: Button
    private lateinit var duplicateTabProgress: ProgressBar
    private lateinit var similarTabProgress: ProgressBar
    private lateinit var list: RecyclerView
    private lateinit var adapter: PhotoAdapter
    private lateinit var fileAdapter: FileAdapter
    private lateinit var categoryTabs: LinearLayout
    private lateinit var filesSortBar: LinearLayout
    private lateinit var filesSortDate: CheckBox
    private lateinit var filesSortSize: CheckBox
    private lateinit var introLabel: TextView
    private lateinit var sectionMenuButton: ImageButton
    private lateinit var languageMenuButton: ImageButton
    private lateinit var grid: GridLayoutManager
    private val selected = linkedSetOf<Uri>()
    private val selectedFiles = linkedSetOf<File>()
    private var photos: List<Photo> = emptyList()
    private var results = Results(emptyList(), emptyList())
    private var showingDuplicates = true
    private var pendingDelete = emptyList<Uri>()
    private var scanRun = 0
    private var pendingManualRefresh = false
    private var showingFiles = false
    private var duplicateFiles: List<ScannedFile> = emptyList()
    private var sortingFilesBySize = true
    private var indexedFileCount = 0
    private var filesHaveBeenScanned = false
    private var fileScanPendingPermission = false
    private lateinit var authRepository: AuthRepository
    private lateinit var userProfileRepository: UserProfileRepository
    private var accountAuthState: AuthState = AuthState.Loading
    private var accountProfile: UserProfile? = null
    private var accountStatusView: TextView? = null
    private var accountNameView: TextView? = null
    private var accountEmailView: TextView? = null
    private var accountProfileErrorView: TextView? = null
    private var profileSyncGeneration = 0

    companion object {
        private const val STATE_SHOWING_FILES = "showing_files"
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        continueAfterPermission(pendingManualRefresh)
        pendingManualRefresh = false
    }
    private val deleteLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val removed = pendingDelete.toSet()
            photos = photos.filterNot { removed.contains(it.uri) }
            selected.removeAll(removed)
            results = groupPhotos(photos)
            render()
            showStatus(getString(R.string.delete_success_status))
            AlertDialog.Builder(this)
                .setTitle(R.string.delete_success_title)
                .setMessage(getString(R.string.delete_success_message, removed.size))
                .setPositiveButton(R.string.got_it, null)
                .show()
        } else {
            status.text = getString(if (showingFiles) R.string.files_delete_cancelled else R.string.delete_cancelled)
        }
        pendingDelete = emptyList()
        updateDeleteButton()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showingFiles = savedInstanceState?.getBoolean(STATE_SHOWING_FILES) ?: false
        window.decorView.layoutDirection = resources.configuration.layoutDirection
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
            setBackgroundColor(pageColor)
        }
        ViewCompat.setOnApplyWindowInsetsListener(page) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(dp(16) + bars.left, dp(14) + bars.top, dp(16) + bars.right, dp(10) + bars.bottom)
            insets
        }
        val header = FrameLayout(this)
        val title = text(getString(R.string.app_name), 28, true).apply {
            setTextColor(ink)
            gravity = Gravity.RIGHT or Gravity.CENTER_VERTICAL
        }
        header.addView(title, FrameLayout.LayoutParams(-1, dp(48), Gravity.CENTER))
        val headerActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // Header controls keep a fixed physical order in every app language.
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        sectionMenuButton = ImageButton(this).apply {
            setImageResource(R.drawable.ic_menu)
            contentDescription = getString(R.string.section_menu_title)
            background = rounded(0xFFE2EEEA.toInt(), 12, 0)
            setPadding(dp(11), dp(11), dp(11), dp(11))
            setOnClickListener { showSectionMenu() }
        }
        headerActions.addView(sectionMenuButton, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(6) })
        languageMenuButton = ImageButton(this).apply {
            setImageResource(R.drawable.ic_language)
            contentDescription = getString(R.string.language_icon_description)
            background = rounded(0xFFE2EEEA.toInt(), 12, 0)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { showLanguageMenu(this) }
        }
        headerActions.addView(languageMenuButton, LinearLayout.LayoutParams(dp(44), dp(44)))
        header.addView(headerActions, FrameLayout.LayoutParams(-2, dp(48), Gravity.LEFT or Gravity.CENTER_VERTICAL))
        page.addView(header, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(2) })
        introLabel = text(getString(R.string.intro), 14, false).apply {
            setTextColor(supporting); setPadding(0, dp(3), 0, dp(10)); setLineSpacing(dp(2).toFloat(), 1f)
        }
        page.addView(introLabel)
        status = text(getString(R.string.status_start), 13, false).apply {
            setTextColor(supporting); setPadding(dp(14), dp(11), dp(14), dp(11)); setLineSpacing(dp(2).toFloat(), 1f)
            background = rounded(0xFFE2EEEA.toInt(), 12, 0)
        }
        page.addView(status)
        scanProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(0xFF168BFA.toInt())
            progressBackgroundTintList = ColorStateList.valueOf(0xFFD5E4F2.toInt())
            visibility = View.GONE
        }
        page.addView(scanProgress, LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(6) })
        scanButton = Button(this).apply {
            text = getString(R.string.scan_gallery)
            styleButton(this, brandGreen, 0xFFFFFFFF.toInt())
            // Keep the gallery action visually distinct from the neutral category tabs.
            setOnClickListener { scanCurrentSection(manual = true) }
        }
        page.addView(scanButton, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(12); bottomMargin = dp(10) })
        filesSortBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = rounded(0xFFE2EEEA.toInt(), 12, 0)
        }
        filesSortBar.addView(text(getString(R.string.files_sort_by), 13, true).apply { setTextColor(ink) },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        filesSortDate = CheckBox(this).apply { text = getString(R.string.files_sort_date); textSize = 13f }
        filesSortSize = CheckBox(this).apply { text = getString(R.string.files_sort_size); textSize = 13f }
        filesSortDate.buttonTintList = ColorStateList.valueOf(brandGreen)
        filesSortSize.buttonTintList = ColorStateList.valueOf(brandGreen)
        filesSortSize.isChecked = true
        filesSortDate.setOnClickListener {
            if (filesSortDate.isChecked) {
                filesSortSize.isChecked = false
                sortingFilesBySize = false
                renderFiles()
            } else filesSortDate.isChecked = true
        }
        filesSortSize.setOnClickListener {
            if (filesSortSize.isChecked) {
                filesSortDate.isChecked = false
                sortingFilesBySize = true
                renderFiles()
            } else filesSortSize.isChecked = true
        }
        filesSortBar.addView(filesSortDate, LinearLayout.LayoutParams(0, -2, 1f))
        filesSortBar.addView(filesSortSize, LinearLayout.LayoutParams(0, -2, 1f))
        page.addView(filesSortBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        filesSortBar.visibility = View.GONE
        categoryTabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        duplicateTab = Button(this).apply { styleButton(this, 0xFFD6D8D7.toInt(), ink); setOnClickListener { showingDuplicates = true; render() } }
        similarTab = Button(this).apply { styleButton(this, 0xFFD6D8D7.toInt(), ink); setOnClickListener { showingDuplicates = false; render() } }
        val duplicateTabFrame = FrameLayout(this)
        duplicateTabFrame.addView(duplicateTab, FrameLayout.LayoutParams(-1, -1))
        duplicateTabProgress = createTabProgress().also { duplicateTabFrame.addView(it, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER_VERTICAL or Gravity.LEFT).apply { leftMargin = dp(12) }) }
        val similarTabFrame = FrameLayout(this)
        similarTabFrame.addView(similarTab, FrameLayout.LayoutParams(-1, -1))
        similarTabProgress = createTabProgress().also { similarTabFrame.addView(it, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER_VERTICAL or Gravity.LEFT).apply { leftMargin = dp(12) }) }
        categoryTabs.addView(duplicateTabFrame, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        categoryTabs.addView(similarTabFrame, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(6) })
        page.addView(categoryTabs, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(8) })

        list = RecyclerView(this).apply { setBackgroundColor(pageColor); itemAnimator = null; clipToPadding = false; setPadding(0, dp(2), 0, dp(4)) }
        adapter = PhotoAdapter()
        fileAdapter = FileAdapter()
        list.adapter = adapter
        grid = GridLayoutManager(this, 2)
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = if (!showingFiles && adapter.rows.getOrNull(position) is Row.Heading) 2 else 1
        }
        list.layoutManager = grid
        page.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(4))
            setBackgroundColor(pageColor)
        }
        selectionLabel = text(getString(R.string.selection_none), 13, true).apply {
            setTextColor(supporting)
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        footer.addView(selectionLabel)
        val deleteColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(0xFFB3261D.toInt(), 0xFFD6D8D7.toInt())
        )
        val deleteTextColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(0xFFFFFFFF.toInt(), 0xFF68736F.toInt())
        )
        deleteButton = Button(this).apply {
            text = getString(R.string.delete_selected, 0)
            isEnabled = false
            minHeight = dp(56)
            isAllCaps = false
            backgroundTintList = deleteColors
            setTextColor(deleteTextColors)
            val icon = this@MainActivity.getDrawable(R.drawable.ic_delete)?.mutate()?.apply { setTintList(deleteTextColors) }
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
            compoundDrawablePadding = dp(8)
            background = rounded(0xFFB3261D.toInt(), 14, 0)
            backgroundTintList = deleteColors
            setPadding(dp(18), dp(8), dp(18), dp(8))
            setOnClickListener { if (showingFiles) requestDeleteFiles() else requestDelete() }
        }
        footer.addView(deleteButton, LinearLayout.LayoutParams(-1, -2))
        page.addView(footer)
        setContentView(page)
        userProfileRepository = UserProfileRepository(this)
        authRepository = AuthRepository(this)
        authRepository.start { state ->
            accountAuthState = state
            accountStatusView?.setText(accountStatusText(state))
            synchronizeAccountProfile()
        }
        if (showingFiles) {
            categoryTabs.visibility = View.GONE
            filesSortBar.visibility = View.VISIBLE
            introLabel.setText(R.string.files_intro)
            scanButton.setText(R.string.files_scan_button)
            list.adapter = fileAdapter
            grid.spanCount = 1
            renderFiles()
            ensureFilesAccess()
        } else {
            render()
            ensurePermission()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_SHOWING_FILES, showingFiles)
        super.onSaveInstanceState(outState)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun showLanguageMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(2, 0, 0, getString(R.string.language_menu_title)).isEnabled = false
        popup.menu.add(0, 1, 1, getString(R.string.language_persian)).isCheckable = true
        popup.menu.add(0, 2, 2, getString(R.string.language_english)).isCheckable = true
        popup.menu.add(0, 3, 3, getString(R.string.language_spanish)).isCheckable = true
        popup.menu.setGroupCheckable(0, true, true)
        val currentLanguage = AppLocale.language(this)
        val selectedItem = when (currentLanguage) {
            "fa" -> 1
            "es" -> 3
            else -> 2
        }
        popup.menu.findItem(selectedItem).isChecked = true
        popup.setOnMenuItemClickListener { item ->
            val language = when (item.itemId) {
                1 -> "fa"
                3 -> "es"
                else -> "en"
            }
            if (language != currentLanguage) {
                AppLocale.saveLanguage(this, language)
                recreate()
            }
            true
        }
        popup.show()
    }

    private fun showSectionMenu() {
        val drawer = Dialog(this)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = resources.configuration.layoutDirection
            setBackgroundColor(Color.WHITE)
            setPadding(dp(18), dp(28), dp(18), dp(18))
        }

        panel.addView(text(getString(R.string.app_name), 26, true).apply {
            setTextColor(ink)
            setPadding(dp(8), dp(4), dp(8), dp(24))
        })

        addDrawerItem(panel, R.drawable.ic_drawer_photos, R.string.section_photos, !showingFiles) {
            drawer.dismiss()
            switchSection(showFiles = false)
        }
        addDrawerItem(panel, R.drawable.ic_drawer_files, R.string.section_files, showingFiles) {
            drawer.dismiss()
            switchSection(showFiles = true)
        }

        panel.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        val divider = View(this).apply { setBackgroundColor(0xFFE2E8E5.toInt()) }
        panel.addView(divider, LinearLayout.LayoutParams(-1, dp(1)).apply { bottomMargin = dp(14) })

        val profileRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(10), dp(8), dp(12))
        }
        val avatar = FrameLayout(this).apply {
            background = rounded(0xFFE2EEEA.toInt(), 28, 0)
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_account)
                setColorFilter(brandGreen)
                contentDescription = getString(R.string.account_avatar_description)
                setPadding(dp(9), dp(9), dp(9), dp(9))
            }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        }
        profileRow.addView(avatar, LinearLayout.LayoutParams(dp(48), dp(48)))
        val profileText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        profileText.addView(text(getString(R.string.account_title), 15, true).apply { setTextColor(ink) })
        val accountName = text("", 13, true).apply {
            setTextColor(ink)
            setPadding(0, dp(3), 0, 0)
        }
        accountNameView = accountName
        profileText.addView(accountName)
        val accountEmail = text("", 12, false).apply {
            setTextColor(supporting)
            setPadding(0, dp(2), 0, 0)
        }
        accountEmailView = accountEmail
        profileText.addView(accountEmail)
        val accountStatus = text(accountStatusText(accountAuthState), 12, false).apply {
            setTextColor(supporting)
            setPadding(0, dp(3), 0, 0)
        }
        accountStatusView = accountStatus
        profileText.addView(accountStatus)
        val profileError = text(getString(R.string.account_profile_unavailable), 11, false).apply {
            setTextColor(supporting)
            setPadding(0, dp(3), 0, 0)
            visibility = View.GONE
        }
        accountProfileErrorView = profileError
        profileText.addView(profileError)
        renderAccountProfile()
        drawer.setOnDismissListener {
            if (accountStatusView === accountStatus) accountStatusView = null
            if (accountNameView === accountName) accountNameView = null
            if (accountEmailView === accountEmail) accountEmailView = null
            if (accountProfileErrorView === profileError) accountProfileErrorView = null
        }
        profileRow.addView(profileText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        panel.addView(profileRow)

        addAccountAction(panel, R.string.account_continue_google, primary = true) {
            drawer.dismiss()
            val progress = showAuthProgressDialog()
            authRepository.signInWithGoogle(this, linkAnonymousUser = true) { result ->
                progress.dismiss()
                handleAuthOperation(result, R.string.auth_google_success) {
                    val retryProgress = showAuthProgressDialog()
                    authRepository.signInWithGoogle(this, linkAnonymousUser = false) { retryResult ->
                        retryProgress.dismiss()
                        handleAuthOperation(retryResult, R.string.auth_google_success)
                    }
                }
            }
        }
        addAccountAction(panel, R.string.account_sign_in_email) { showEmailDialog(createAccount = false) }
        addAccountAction(panel, R.string.account_create_account) { showEmailDialog(createAccount = true) }
        addAccountAction(panel, R.string.account_forgot_password) { showPasswordResetDialog() }

        when (accountAuthState) {
            AuthState.Anonymous -> addAccountAction(panel, R.string.account_continue_guest) { drawer.dismiss() }
            AuthState.SignedOut, is AuthState.Error -> addAccountAction(panel, R.string.account_retry) {
                authRepository.retryGuestSignIn()
            }
            is AuthState.Google, is AuthState.Email -> addAccountAction(panel, R.string.account_sign_out) {
                drawer.dismiss()
                val progress = showAuthProgressDialog()
                authRepository.signOutToGuest { result ->
                    progress.dismiss()
                    handleAuthOperation(result, R.string.auth_signed_out)
                }
            }
            else -> Unit
        }

        drawer.setContentView(panel)
        drawer.setCanceledOnTouchOutside(true)
        drawer.show()
        drawer.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.WHITE))
            setDimAmount(0.42f)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setGravity(Gravity.LEFT or Gravity.TOP)
            val panelWidth = (resources.displayMetrics.widthPixels * 0.84f).toInt().coerceAtMost(dp(380))
            setLayout(panelWidth, ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }

    private fun addDrawerItem(
        panel: LinearLayout,
        iconResource: Int,
        labelResource: Int,
        isSelected: Boolean,
        onClick: () -> Unit
    ) {
        val item = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = resources.configuration.layoutDirection
            setPadding(dp(14), 0, dp(14), 0)
            background = rounded(if (isSelected) 0xFFE2EEEA.toInt() else Color.TRANSPARENT, 14, 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        item.addView(ImageView(this).apply {
            setImageResource(iconResource)
            setColorFilter(brandGreen)
            contentDescription = null
        }, LinearLayout.LayoutParams(dp(24), dp(24)))
        item.addView(text(getString(labelResource), 17, isSelected).apply {
            setTextColor(if (isSelected) brandGreen else ink)
        }, LinearLayout.LayoutParams(-1, -2).apply { marginStart = dp(18) })
        panel.addView(item, LinearLayout.LayoutParams(-1, dp(56)).apply { bottomMargin = dp(8) })
    }

    private fun addAccountAction(
        panel: LinearLayout,
        labelResource: Int,
        primary: Boolean = false,
        onClick: () -> Unit
    ) {
        val button = Button(this).apply {
            text = getString(labelResource)
            styleButton(this, if (primary) brandGreen else 0xFFE2EEEA.toInt(), if (primary) Color.WHITE else ink)
            setOnClickListener { onClick() }
        }
        panel.addView(button, LinearLayout.LayoutParams(-1, dp(46)).apply {
            topMargin = dp(3)
            bottomMargin = dp(3)
        })
    }

    private fun showEmailDialog(createAccount: Boolean) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
        }
        val emailField = EditText(this).apply {
            hint = getString(R.string.auth_email_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setSingleLine(true)
            setAutofillHints("emailAddress")
        }
        val passwordField = EditText(this).apply {
            hint = getString(R.string.auth_password_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setAutofillHints("password")
        }
        val progress = ProgressBar(this).apply { visibility = View.GONE }
        val resultText = text("", 13, false).apply { setTextColor(supporting); visibility = View.GONE }
        content.addView(emailField)
        content.addView(passwordField)
        content.addView(progress, LinearLayout.LayoutParams(dp(32), dp(32)).apply { gravity = Gravity.CENTER; topMargin = dp(8) })
        content.addView(resultText)

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (createAccount) R.string.account_create_account else R.string.account_sign_in_email)
            .setView(content)
            .setNegativeButton(R.string.later, null)
            .setPositiveButton(if (createAccount) R.string.auth_create_action else R.string.auth_sign_in_action, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val email = emailField.text?.toString().orEmpty()
                val password = passwordField.text?.toString().orEmpty()
                if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches()) {
                    emailField.error = getString(R.string.auth_invalid_email)
                    return@setOnClickListener
                }
                if (createAccount && password.length < 6) {
                    passwordField.error = getString(R.string.auth_password_too_short)
                    return@setOnClickListener
                }
                if (!createAccount && password.isBlank()) {
                    passwordField.error = getString(R.string.auth_password_required)
                    return@setOnClickListener
                }

                val submit = {
                    progress.visibility = View.VISIBLE
                    resultText.visibility = View.VISIBLE
                    resultText.setText(R.string.auth_loading)
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                    val callback: (AuthOperationResult) -> Unit = { result ->
                        progress.visibility = View.GONE
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                        if (result == AuthOperationResult.Success) {
                            dialog.dismiss()
                            showAuthMessage(R.string.auth_success_title, if (createAccount) R.string.auth_registration_success else R.string.auth_email_success)
                        } else {
                            resultText.setText(authErrorMessage(result))
                            if (result == AuthOperationResult.CredentialAlreadyInUse) {
                                dialog.dismiss()
                                showCredentialConflict { showEmailDialog(createAccount = false) }
                            }
                        }
                    }
                    if (createAccount) authRepository.registerWithEmail(email, password, callback)
                    else authRepository.signInWithEmail(email, password, callback)
                }

                if (!createAccount && accountAuthState == AuthState.Anonymous) {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.auth_guest_switch_title)
                        .setMessage(R.string.auth_guest_switch_message)
                        .setNegativeButton(R.string.later, null)
                        .setPositiveButton(R.string.auth_sign_in_action) { _, _ -> submit() }
                        .show()
                } else submit()
            }
        }
        dialog.show()
    }

    private fun showPasswordResetDialog() {
        val emailField = EditText(this).apply {
            hint = getString(R.string.auth_email_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setSingleLine(true)
            setAutofillHints("emailAddress")
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.account_forgot_password)
            .setMessage(R.string.auth_reset_password_prompt)
            .setView(emailField)
            .setNegativeButton(R.string.later, null)
            .setPositiveButton(R.string.auth_send_reset, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val email = emailField.text?.toString().orEmpty()
                if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches()) {
                    emailField.error = getString(R.string.auth_invalid_email)
                    return@setOnClickListener
                }
                dialog.dismiss()
                val progress = showAuthProgressDialog()
                authRepository.sendPasswordReset(email) { result ->
                    progress.dismiss()
                    handleAuthOperation(result, R.string.auth_reset_sent)
                }
            }
        }
        dialog.show()
    }

    private fun showAuthProgressDialog(): AlertDialog {
        val progress = ProgressBar(this).apply { isIndeterminate = true }
        val container = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(20), dp(24), dp(20))
            addView(progress, LinearLayout.LayoutParams(dp(36), dp(36)))
        }
        return AlertDialog.Builder(this)
            .setMessage(R.string.auth_loading)
            .setView(container)
            .setCancelable(false)
            .create()
            .also { it.show() }
    }

    private fun showCredentialConflict(signInExisting: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(R.string.auth_credential_conflict_title)
            .setMessage(R.string.auth_credential_conflict_message)
            .setNegativeButton(R.string.later, null)
            .setPositiveButton(R.string.auth_sign_in_existing) { _, _ -> signInExisting() }
            .show()
    }

    private fun handleAuthOperation(
        result: AuthOperationResult,
        successMessage: Int,
        onCredentialConflict: (() -> Unit)? = null
    ) {
        when (result) {
            AuthOperationResult.Success -> showAuthMessage(R.string.auth_success_title, successMessage)
            AuthOperationResult.Cancelled -> Unit
            AuthOperationResult.Busy -> showAuthMessage(R.string.auth_error_title, R.string.auth_busy)
            AuthOperationResult.NoCredential -> showAuthMessage(R.string.auth_error_title, R.string.auth_google_no_credential)
            AuthOperationResult.CredentialAlreadyInUse -> {
                if (onCredentialConflict != null) showCredentialConflict(onCredentialConflict)
                else showAuthMessage(R.string.auth_credential_conflict_title, R.string.auth_credential_conflict_message)
            }
            is AuthOperationResult.Failure -> {
                val message = when (result.cause) {
                    is AuthInputException -> if (result.cause.input == AuthInputException.Input.EMAIL) R.string.auth_invalid_email else R.string.auth_password_too_short
                    is com.google.firebase.FirebaseNetworkException, is java.io.IOException -> R.string.auth_network_error
                    else -> R.string.auth_generic_error
                }
                showAuthMessage(R.string.auth_error_title, message)
            }
        }
    }

    private fun authErrorMessage(result: AuthOperationResult): String = when (result) {
        AuthOperationResult.Busy -> getString(R.string.auth_busy)
        AuthOperationResult.NoCredential -> getString(R.string.auth_google_no_credential)
        AuthOperationResult.CredentialAlreadyInUse -> getString(R.string.auth_credential_conflict_message)
        is AuthOperationResult.Failure -> when (result.cause) {
            is AuthInputException -> getString(if (result.cause.input == AuthInputException.Input.EMAIL) R.string.auth_invalid_email else R.string.auth_password_too_short)
            is com.google.firebase.FirebaseNetworkException, is java.io.IOException -> getString(R.string.auth_network_error)
            else -> getString(R.string.auth_generic_error)
        }
        else -> ""
    }

    private fun showAuthMessage(title: Int, message: Int) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.okay, null)
            .show()
    }

    private fun accountStatusText(state: AuthState): String = when (state) {
        AuthState.Loading -> getString(R.string.account_loading)
        AuthState.Anonymous -> getString(R.string.account_guest_active)
        is AuthState.Google -> state.email?.let { getString(R.string.account_signed_in_email, it) } ?: getString(R.string.account_google_active)
        is AuthState.Email -> state.email?.let { getString(R.string.account_signed_in_email, it) } ?: getString(R.string.account_email_active)
        AuthState.SignedOut -> getString(R.string.account_signed_out)
        is AuthState.Error -> getString(
            if (state.isNetworkError) R.string.account_network_error else R.string.account_auth_error
        )
    }

    private fun synchronizeAccountProfile() {
        if (!::userProfileRepository.isInitialized) return
        val generation = ++profileSyncGeneration
        val userId = userProfileRepository.currentUserId
        if (userId == null) {
            accountProfile = null
            accountProfileErrorView?.visibility = View.GONE
            renderAccountProfile()
            return
        }
        if (accountProfile?.uid != userId) accountProfile = null
        accountProfileErrorView?.visibility = View.GONE
        renderAccountProfile()
        userProfileRepository.synchronizeCurrentUser { result ->
            if (isFinishing || isDestroyed || generation != profileSyncGeneration) return@synchronizeCurrentUser
            when (result) {
                is ProfileSyncResult.Success -> {
                    if (result.profile.uid == userProfileRepository.currentUserId) {
                        accountProfile = result.profile
                        accountProfileErrorView?.visibility = View.GONE
                        renderAccountProfile()
                    }
                }
                is ProfileSyncResult.Failure -> {
                    accountProfileErrorView?.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun renderAccountProfile() {
        val displayName = accountProfile?.displayName.orEmpty()
        val profileEmail = accountProfile?.email ?: when (val state = accountAuthState) {
            is AuthState.Google -> state.email
            is AuthState.Email -> state.email
            else -> null
        }
        accountNameView?.apply {
            text = displayName
            visibility = if (displayName.isBlank()) View.GONE else View.VISIBLE
        }
        accountEmailView?.apply {
            text = profileEmail.orEmpty()
            visibility = if (profileEmail.isNullOrBlank()) View.GONE else View.VISIBLE
        }
    }

    private fun switchSection(showFiles: Boolean) {
        if (showingFiles == showFiles) return
        showingFiles = showFiles
        showingDuplicates = true
        selected.clear()
        selectedFiles.clear()
        categoryTabs.visibility = if (showFiles) View.GONE else View.VISIBLE
        filesSortBar.visibility = if (showFiles) View.VISIBLE else View.GONE
        introLabel.setText(if (showFiles) R.string.files_intro else R.string.intro)
        scanButton.setText(if (showFiles) R.string.files_scan_button else R.string.scan_gallery)
        list.adapter = if (showFiles) fileAdapter else adapter
        grid.spanCount = if (showFiles) 1 else 2
        if (showFiles) {
            renderFiles()
            if (!filesHaveBeenScanned) ensureFilesAccess()
        } else {
            render()
        }
        updateDeleteButton()
    }

    private fun scanCurrentSection(manual: Boolean) {
        if (showingFiles) ensureFilesAccess(manual) else ensurePermission(manual)
    }

    private fun ensureFilesAccess(manual: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()) {
            if (!filesHaveBeenScanned || manual) scanFiles(manual)
            return
        }
        status.text = getString(R.string.files_access_status)
        AlertDialog.Builder(this)
            .setTitle(R.string.files_access_title)
            .setMessage(R.string.files_access_message)
            .setPositiveButton(R.string.files_access_action) { _, _ ->
                fileScanPendingPermission = true
                val intent = Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
            .setNegativeButton(R.string.later, null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        if (fileScanPendingPermission && showingFiles && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fileScanPendingPermission = false
            if (Environment.isExternalStorageManager()) scanFiles(manual = false)
        }
    }

    private fun scanFiles(manual: Boolean) {
        if (!scanButton.isEnabled) return
        val run = ++scanRun
        selectedFiles.clear()
        updateDeleteButton()
        scanButton.isEnabled = false
        setScanning(true)
        startScanNotification()
        status.text = getString(R.string.files_listing_status)
        scanProgress.isIndeterminate = true
        updateScanNotification(0, 0, isFiles = true)
        scanControl.execute {
            try {
                val roots = getSystemService(StorageManager::class.java).storageVolumes
                    .mapNotNull { it.directory }
                    .filter { it.isDirectory }
                    .distinctBy { it.absolutePath }
                    .ifEmpty { listOf(Environment.getExternalStorageDirectory()) }
                val result = DuplicateFileScanner.scan(roots) { done, total ->
                    runOnUiThread {
                        if (run == scanRun) {
                            status.text = getString(R.string.files_hashing_status, done, total)
                            scanProgress.isIndeterminate = false
                            scanProgress.max = total.coerceAtLeast(1)
                            scanProgress.progress = done
                            updateScanNotification(done, total, isFiles = true)
                        }
                    }
                }
                runOnUiThread {
                    if (run != scanRun) return@runOnUiThread
                    duplicateFiles = result.duplicates
                    indexedFileCount = result.indexedFileCount
                    filesHaveBeenScanned = true
                    scanButton.isEnabled = true
                    setScanning(false)
                    stopScanNotification()
                    val summary = getString(R.string.files_scan_summary, indexedFileCount, duplicateFiles.size)
                    status.text = summary
                    renderFiles()
                    if (manual) {
                        val title = when {
                            indexedFileCount == 0 -> getString(R.string.files_empty_title)
                            duplicateFiles.isEmpty() -> getString(R.string.files_no_duplicates_title)
                            else -> getString(R.string.refresh_complete_title)
                        }
                        val message = when {
                            indexedFileCount == 0 -> getString(R.string.files_empty_message)
                            duplicateFiles.isEmpty() -> getString(R.string.files_no_duplicates_message, indexedFileCount)
                            else -> summary
                        }
                        AlertDialog.Builder(this)
                            .setTitle(title)
                            .setMessage(message)
                            .setPositiveButton(R.string.okay, null)
                            .show()
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    if (run == scanRun) {
                        scanButton.isEnabled = true
                        setScanning(false)
                        stopScanNotification()
                        scanProgress.visibility = View.GONE
                        status.text = getString(R.string.files_scan_failed)
                    }
                }
            }
        }
    }

    private fun renderFiles() {
        val rows = ArrayList<FileRow>()
        rows.add(FileRow.Heading(getString(R.string.files_section_title, duplicateFiles.size), true))
        rows.add(FileRow.Heading(getString(R.string.files_section_explanation), true))
        val sortedFiles = if (sortingFilesBySize) {
            duplicateFiles.sortedWith(compareByDescending<ScannedFile> { it.sizeBytes }.thenByDescending { it.modifiedAtMillis })
        } else {
            duplicateFiles.sortedWith(compareByDescending<ScannedFile> { it.modifiedAtMillis }.thenByDescending { it.sizeBytes })
        }
        sortedFiles.forEach { rows.add(FileRow.Item(it)) }
        if (duplicateFiles.isEmpty()) {
            val message = if (filesHaveBeenScanned) R.string.files_none_in_category else R.string.files_not_scanned
            rows.add(FileRow.Heading(getString(message), true))
        }
        fileAdapter.setRows(rows)
        updateDeleteButton()
    }

    private fun requestDeleteFiles() {
        val targets = selectedFiles.toList()
        if (targets.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.files_delete_confirm_title)
            .setMessage(getString(R.string.files_delete_confirm_message, targets.size))
            .setNegativeButton(R.string.later, null)
            .setPositiveButton(R.string.files_delete_confirm_action) { _, _ -> deleteFiles(targets) }
            .show()
    }

    private fun deleteFiles(targets: List<File>) {
        scanButton.isEnabled = false
        scanProgress.isIndeterminate = true
        setScanning(true)
        scanControl.execute {
            val deletedFiles = targets.filter { it.delete() }
            val deleted = deletedFiles.size
            runOnUiThread {
                scanButton.isEnabled = true
                setScanning(false)
                if (deleted > 0) {
                    val deletedSet = deletedFiles.toSet()
                    duplicateFiles = duplicateFiles.filterNot { deletedSet.contains(it.file) }
                        .groupBy { it.sha256 }
                        .values
                        .filter { it.size > 1 }
                        .flatMap { files -> files.map { it.copy(duplicateCount = files.size) } }
                    indexedFileCount = (indexedFileCount - deleted).coerceAtLeast(0)
                    selectedFiles.removeAll(deletedSet)
                    status.text = getString(R.string.files_delete_success_status)
                    renderFiles()
                    AlertDialog.Builder(this)
                        .setTitle(R.string.files_delete_success_title)
                        .setMessage(getString(R.string.files_delete_success_message, deleted))
                        .setPositiveButton(R.string.got_it, null)
                        .show()
                }
                if (deleted < targets.size) {
                    status.text = getString(R.string.files_delete_failed, targets.size - deleted)
                    renderFiles()
                }
            }
        }
    }

    private fun openFile(file: ScannedFile) {
        val extension = file.file.extension.lowercase()
        val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "*/*"
        val uri = runCatching { FileProvider.getUriForFile(this, "$packageName.fileprovider", file.file) }.getOrNull()
        if (uri == null) {
            status.text = getString(R.string.files_open_error)
            return
        }
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(viewIntent)
        } catch (_: ActivityNotFoundException) {
            status.text = getString(R.string.files_open_error)
        }
    }

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun styleButton(button: Button, backgroundColor: Int, textColor: Int) {
        button.isAllCaps = false
        button.textSize = 14f
        button.setTypeface(button.typeface, android.graphics.Typeface.BOLD)
        button.setTextColor(textColor)
        button.background = rounded(backgroundColor, 13, 0)
        button.setPadding(dp(12), dp(7), dp(12), dp(7))
        button.minHeight = dp(48)
        button.stateListAnimator = null
    }

    private fun createTabProgress() = ProgressBar(this).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(0xFF168BFA.toInt())
        visibility = View.GONE
        isClickable = false
    }

    private fun text(value: String, size: Int, bold: Boolean): TextView = TextView(this).apply {
        text = value; textSize = size.toFloat(); gravity = Gravity.START
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun ensurePermission(manual: Boolean = false) {
        pendingManualRefresh = manual
        val permissions = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val hasImages = checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
        val hasSelectedOnly = Build.VERSION.SDK_INT >= 34 &&
            checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
        if (hasImages) {
            scanGallery(manual)
            pendingManualRefresh = false
        } else if (hasSelectedOnly) {
            showFullGalleryAccessMessage()
        } else permissionLauncher.launch(permissions)
    }

    private fun continueAfterPermission(manual: Boolean) {
        if (checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED) {
            scanGallery(manual)
        } else if (Build.VERSION.SDK_INT >= 34 &&
            checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED) {
            showFullGalleryAccessMessage()
        } else {
            status.text = getString(R.string.permission_full_status)
        }
    }

    private fun showFullGalleryAccessMessage() {
        AlertDialog.Builder(this)
            .setTitle(R.string.permission_full_title)
            .setMessage(R.string.permission_full_message)
            .setPositiveButton(R.string.open_settings) { _, _ ->
                val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                startActivity(intent)
            }
            .setNegativeButton(R.string.later, null)
            .show()
    }

    private fun scanGallery(manual: Boolean = false) {
        if (!scanButton.isEnabled) return
        val run = ++scanRun
        selected.clear()
        updateDeleteButton()
        scanButton.isEnabled = false
        setScanning(true)
        startScanNotification()
        status.text = getString(R.string.status_listing)
        scanProgress.isIndeterminate = true
        scanControl.execute {
            try {
                val metadata = queryMetadata()
                runOnUiThread {
                    if (run == scanRun) {
                        status.text = getString(R.string.status_analyzing_count, metadata.size)
                        scanProgress.isIndeterminate = false
                        scanProgress.max = metadata.size.coerceAtLeast(1)
                        scanProgress.progress = 0
                    }
                }
                val completion = ExecutorCompletionService<Photo?>(scanPool)
                metadata.forEach { meta -> completion.submit(Callable { fingerprint(meta) }) }
                var done = 0
                val scanned = ArrayList<Photo>(metadata.size)
                repeat(metadata.size) {
                    val photo = completion.take().get()
                    if (photo != null) scanned.add(photo)
                    done++
                    if (done % 10 == 0 || done == metadata.size) {
                        val current = done
                        runOnUiThread {
                            if (run == scanRun) {
                                status.text = getString(R.string.status_analyzing_progress, current, metadata.size)
                                scanProgress.progress = current
                                updateScanNotification(current, metadata.size)
                            }
                        }
                    }
                }
                val fresh = scanned.sortedByDescending { it.dateSeconds }
                val grouped = groupPhotos(fresh)
                runOnUiThread {
                    if (run != scanRun) return@runOnUiThread
                    photos = fresh
                    results = grouped
                    scanButton.isEnabled = true
                    setScanning(false)
                    stopScanNotification()
                    val groupedPhotoCount = (grouped.duplicates + grouped.similar).flatMap { it.photos }.map { it.uri }.toSet().size
                    val ungroupedCount = (fresh.size - groupedPhotoCount).coerceAtLeast(0)
                    val unreadCount = (metadata.size - fresh.size).coerceAtLeast(0)
                    val summary = getString(R.string.scan_summary, fresh.size, metadata.size, grouped.duplicates.size, grouped.similar.size)
                    showStatus(summary)
                    render()
                    if (manual) {
                        val notes = buildList {
                            if (ungroupedCount > 0) add(getString(R.string.unmatched_count, ungroupedCount))
                            if (unreadCount > 0) add(getString(R.string.unread_count, unreadCount))
                        }
                        val extra = if (notes.isEmpty()) "" else "\n\n${notes.joinToString("\n")}"
                        val noImages = metadata.isEmpty()
                        val noMatches = grouped.duplicates.isEmpty() && grouped.similar.isEmpty()
                        val title = when {
                            noImages -> getString(R.string.gallery_empty_title)
                            noMatches -> getString(R.string.no_matches_title)
                            else -> getString(R.string.refresh_complete_title)
                        }
                        val message = when {
                            noImages -> getString(R.string.gallery_empty_message)
                            noMatches -> getString(R.string.no_matches_message, fresh.size, extra)
                            else -> summary + extra
                        }
                        AlertDialog.Builder(this)
                            .setTitle(title)
                            .setMessage(message)
                            .setPositiveButton(R.string.okay, null)
                            .show()
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    if (run == scanRun) {
                        scanButton.isEnabled = true
                        setScanning(false)
                        stopScanNotification()
                        scanProgress.visibility = View.GONE
                        status.text = getString(R.string.scan_failed)
                    }
                }
            }
        }
    }

    private fun queryMetadata(): List<Meta> {
        val out = ArrayList<Meta>()
        val columns = arrayOf(
            MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_MODIFIED, MediaStore.Images.Media.SIZE, MediaStore.Images.Media.WIDTH, MediaStore.Images.Media.HEIGHT
        )
        val volumes = MediaStore.getExternalVolumeNames(this).ifEmpty { setOf(MediaStore.VOLUME_EXTERNAL_PRIMARY) }
        for (volume in volumes) {
        val collection = MediaStore.Images.Media.getContentUri(volume)
        contentResolver.query(collection, columns, null, null, "${MediaStore.Images.Media.DATE_ADDED} DESC")?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            val dateTakenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
            val modCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val widthCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
            val heightCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
            while (cursor.moveToNext()) {
                val uri = ContentUris.withAppendedId(collection, cursor.getLong(idCol))
                // Gallery chronology follows capture time; fall back to indexed-added time when EXIF capture time is absent.
                val capturedAtMillis = cursor.getLong(dateTakenCol)
                val sortTimestampSeconds = if (capturedAtMillis > 0) capturedAtMillis / 1000 else cursor.getLong(dateCol)
                out.add(Meta(uri, cursor.getString(nameCol) ?: getString(R.string.generic_photo_name), sortTimestampSeconds, cursor.getLong(modCol), cursor.getLong(sizeCol), cursor.getInt(widthCol), cursor.getInt(heightCol)))
            }
        }
        }
        return out
    }

    private fun fingerprint(meta: Meta): Photo? = runCatching {
        val bitmap = try {
            contentResolver.loadThumbnail(meta.uri, Size(256, 256), null)
        } catch (_: Exception) {
            val options = BitmapFactory.Options().apply { inSampleSize = 8 }
            contentResolver.openInputStream(meta.uri).use { BitmapFactory.decodeStream(it, null, options) }
        } ?: return null
        val (hash, averageHash, pHash, quality) = calculateMetrics(bitmap, meta.width, meta.height)
        bitmap.recycle()
        val sha = MessageDigest.getInstance("SHA-256")
        contentResolver.openInputStream(meta.uri).use { input ->
            requireNotNull(input) { getString(R.string.image_file_unreadable) }
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                sha.update(buffer, 0, count)
            }
        }
        val sha256 = sha.digest().joinToString("") { "%02x".format(it) }
        Photo(meta.uri, meta.name, meta.date, meta.modified, meta.bytes, meta.width, meta.height, sha256, hash, averageHash, pHash, quality)
    }.getOrNull()

    private fun calculateMetrics(bitmap: Bitmap, width: Int, height: Int): Metrics {
        val hashBitmap = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
        var hash = 0L
        for (y in 0 until 8) for (x in 0 until 8) {
            if (luma(hashBitmap.getPixel(x, y)) > luma(hashBitmap.getPixel(x + 1, y))) hash = (hash shl 1) or 1L else hash = hash shl 1
        }
        hashBitmap.recycle()
        val averageBitmap = Bitmap.createScaledBitmap(bitmap, 8, 8, true)
        val averagePixels = IntArray(64)
        var averageSum = 0L
        for (y in 0 until 8) for (x in 0 until 8) {
            val index = y * 8 + x
            val value = luma(averageBitmap.getPixel(x, y))
            averagePixels[index] = value
            averageSum += value
        }
        averageBitmap.recycle()
        val averageLevel = (averageSum / 64).toInt()
        var averageHash = 0L
        averagePixels.forEach { value -> averageHash = (averageHash shl 1) or if (value >= averageLevel) 1L else 0L }
        val pHash = calculatePHash(bitmap)
        val small = Bitmap.createScaledBitmap(bitmap, 64, 64, true)
        var sum = 0.0; var squares = 0.0; var edges = 0.0; var color = 0.0
        val values = IntArray(64 * 64)
        for (y in 0 until 64) for (x in 0 until 64) {
            val pixel = small.getPixel(x, y)
            val lum = luma(pixel)
            val i = y * 64 + x
            values[i] = lum
            sum += lum; squares += lum.toDouble() * lum
            val r = pixel shr 16 and 255; val g = pixel shr 8 and 255; val b = pixel and 255
            val max = maxOf(r, g, b); val min = minOf(r, g, b)
            color += if (max == 0) 0.0 else (max - min).toDouble() / max
            if (x > 0) edges += abs(lum - values[i - 1])
            if (y > 0) edges += abs(lum - values[i - 64])
        }
        small.recycle()
        val count = 4096.0
        val mean = sum / count
        val deviation = sqrt((squares / count - mean * mean).coerceAtLeast(0.0))
        val sharpness = (edges / (2 * 64 * 63) / 45.0).coerceIn(0.0, 1.0)
        val exposure = (1.0 - abs(mean - 127.5) / 127.5).coerceIn(0.0, 1.0)
        val contrast = (deviation / 70.0).coerceIn(0.0, 1.0)
        val resolution = (ln((width.toLong().coerceAtLeast(1) * height.toLong().coerceAtLeast(1)).toDouble()) / ln(48_000_000.0)).coerceIn(0.0, 1.0)
        val colorfulness = color / count
        val quality = 0.45 * sharpness + 0.20 * exposure + 0.15 * contrast + 0.15 * resolution + 0.05 * colorfulness
        return Metrics(hash, averageHash, pHash, quality)
    }

    private data class Metrics(val dHash: Long, val averageHash: Long, val pHash: Long, val quality: Double)

    private fun calculatePHash(bitmap: Bitmap): Long {
        val size = 32
        val gray = Bitmap.createScaledBitmap(bitmap, size, size, true)
        val values = Array(size) { y -> IntArray(size) { x -> luma(gray.getPixel(x, y)) } }
        gray.recycle()
        val coeff = Array(8) { u -> DoubleArray(8) { v ->
            var sum = 0.0
            for (y in 0 until size) for (x in 0 until size) {
                sum += values[y][x] * kotlin.math.cos((2 * x + 1) * u * Math.PI / (2 * size)) *
                    kotlin.math.cos((2 * y + 1) * v * Math.PI / (2 * size))
            }
            sum
        } }
        val frequencies = DoubleArray(63)
        var position = 0
        for (y in 0 until 8) for (x in 0 until 8) {
            if (x != 0 || y != 0) frequencies[position++] = coeff[y][x]
        }
        frequencies.sort()
        val median = frequencies[31]
        var hash = 0L
        for (y in 0 until 8) for (x in 0 until 8) hash = (hash shl 1) or if (coeff[y][x] >= median) 1L else 0L
        return hash
    }

    private fun luma(pixel: Int): Int = ((pixel shr 16 and 255) * 299 + (pixel shr 8 and 255) * 587 + (pixel and 255) * 114) / 1000

    private fun groupPhotos(items: List<Photo>): Results {
        val exactBuckets = items.distinctBy { it.uri }.groupBy { it.sha256 }
        val duplicates = exactBuckets.values.filter { it.size > 1 }
            .map { PhotoGroup(it.sortedByDescending { photo -> photo.dateSeconds }) }
            // Order groups by their newest photo, so recent groups appear first.
            .sortedByDescending { group -> group.photos.maxOf { photo -> photo.dateSeconds } }
        val duplicateUris = duplicates.flatMap { it.photos }.map { it.uri }.toHashSet()
        val candidates = items.filterNot { duplicateUris.contains(it.uri) }
        if (candidates.size < 2) return Results(duplicates, emptyList())
        val similar = ArrayList<PhotoGroup>()
        val assigned = HashSet<Uri>()
        val ordered = candidates.sortedByDescending { it.quality }
        val pHashBands = Array(8) { HashMap<Int, MutableList<Photo>>() }
        ordered.forEach { photo ->
            for (band in 0 until 8) {
                val key = ((photo.pHash ushr (band * 8)) and 255L).toInt()
                pHashBands[band].getOrPut(key) { ArrayList() }.add(photo)
            }
        }
        for (seed in ordered) {
            if (!assigned.add(seed.uri)) continue
            val cluster = arrayListOf(seed)
            val possible = LinkedHashMap<Uri, Photo>()
            for (band in 0 until 8) {
                val key = ((seed.pHash ushr (band * 8)) and 255L).toInt()
                pHashBands[band][key]?.forEach { possible[it.uri] = it }
            }
            for (candidate in possible.values.sortedByDescending { it.quality }) {
                if (candidate.uri in assigned) continue
                if (cluster.all { areVisuallySimilar(it, candidate) }) {
                    cluster.add(candidate)
                    assigned.add(candidate.uri)
                }
            }
            if (cluster.size > 1) {
                similar.add(PhotoGroup(cluster.sortedByDescending { photo -> photo.dateSeconds }))
            } else {
                assigned.remove(seed.uri)
            }
        }
        // Use the newest capture time in each group as the group-level sort key.
        similar.sortByDescending { group -> group.photos.maxOf { photo -> photo.dateSeconds } }
        return Results(duplicates, similar)
    }

    private fun areVisuallySimilar(a: Photo, b: Photo): Boolean {
        val pDistance = java.lang.Long.bitCount(a.pHash xor b.pHash)
        val dDistance = java.lang.Long.bitCount(a.hash xor b.hash)
        val sameShape = a.width > 0 && a.height > 0 && b.width > 0 && b.height > 0 &&
            abs((a.width.toDouble() / a.height) / (b.width.toDouble() / b.height) - 1.0) <= 0.08
        val closeInTime = abs(a.dateSeconds - b.dateSeconds) <= 15 * 60
        val strictVisualMatch = pDistance <= 6 && dDistance <= 12
        val burstMatch = closeInTime && pDistance <= 3 && dDistance <= 7
        return sameShape && (strictVisualMatch || burstMatch)
    }

    private fun render() {
        duplicateTab.text = getString(R.string.duplicates_tab, results.duplicates.size)
        similarTab.text = getString(R.string.similar_tab, results.similar.size)
        val groups = if (showingDuplicates) results.duplicates else results.similar
        val rows = ArrayList<Row>()
        val sectionTitle = getString(if (showingDuplicates) R.string.duplicates_section else R.string.similar_section, groups.size)
        rows.add(Row.Heading(sectionTitle, true))
        rows.add(Row.Heading(getString(if (showingDuplicates) R.string.duplicates_explanation else R.string.similar_explanation), true))
        groups.forEachIndexed { index, group ->
            val star = group.photos.maxByOrNull { it.quality }?.uri
            rows.add(Row.Heading(getString(R.string.group_title, index + 1, group.photos.size), false))
            group.photos.forEach { rows.add(Row.Cell(it, it.uri == star)) }
        }
        if (groups.isEmpty()) rows.add(Row.Heading(getString(if (photos.isEmpty()) R.string.not_scanned else R.string.no_items_in_category), true))
        adapter.setRows(rows)
        val selectedTab = rounded(brandGreen, 13, 0)
        val idleTab = rounded(0xFFD6D8D7.toInt(), 13, 0)
        duplicateTab.background = if (showingDuplicates) selectedTab else idleTab
        duplicateTab.setTextColor(if (showingDuplicates) 0xFFFFFFFF.toInt() else ink)
        similarTab.background = if (!showingDuplicates) selectedTab else idleTab
        similarTab.setTextColor(if (!showingDuplicates) 0xFFFFFFFF.toInt() else ink)
        updateDeleteButton()
    }

    private fun showStatus(value: String) { status.text = value }

    private fun setScanning(scanning: Boolean) {
        scanProgress.visibility = if (scanning) View.VISIBLE else View.GONE
        duplicateTabProgress.visibility = if (scanning && !showingFiles) View.VISIBLE else View.GONE
        similarTabProgress.visibility = if (scanning && !showingFiles) View.VISIBLE else View.GONE
        sectionMenuButton.isEnabled = !scanning
        languageMenuButton.isEnabled = !scanning
    }

    private fun startScanNotification() {
        ContextCompat.startForegroundService(this, Intent(this, GalleryScanService::class.java))
    }

    private fun updateScanNotification(done: Int, total: Int, isFiles: Boolean = false) {
        val intent = Intent(this, GalleryScanService::class.java).apply {
            action = GalleryScanService.ACTION_PROGRESS
            putExtra(GalleryScanService.EXTRA_DONE, done)
            putExtra(GalleryScanService.EXTRA_TOTAL, total)
            putExtra(GalleryScanService.EXTRA_IS_FILES, isFiles)
        }
        startService(intent)
    }

    private fun stopScanNotification() {
        val intent = Intent(this, GalleryScanService::class.java).setAction(GalleryScanService.ACTION_STOP)
        startService(intent)
    }

    private fun updateDeleteButton() {
        if (!::deleteButton.isInitialized) return
        if (showingFiles) {
            deleteButton.text = getString(R.string.files_delete_selected, selectedFiles.size)
            deleteButton.isEnabled = selectedFiles.isNotEmpty()
            selectionLabel.text = if (selectedFiles.isEmpty()) {
                getString(R.string.files_selection_none)
            } else {
                getString(R.string.files_selection_count, selectedFiles.size)
            }
            return
        }
        deleteButton.text = getString(R.string.delete_selected, selected.size)
        deleteButton.isEnabled = selected.isNotEmpty()
        selectionLabel.text = if (selected.isEmpty()) {
            getString(R.string.selection_none)
        } else {
            getString(R.string.selection_count, selected.size)
        }
    }

    private fun requestDelete(targets: List<Uri> = selected.toList()) {
        if (targets.isEmpty()) return
        pendingDelete = targets.distinct()
        val request = MediaStore.createDeleteRequest(contentResolver, pendingDelete)
        deleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
    }

    private fun showPhotoPreview(photo: Photo) {
        val preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = photo.name
        }
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))
        val close = ImageButton(this).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            contentDescription = getString(R.string.close_preview)
            background = null
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { (tag as? Dialog)?.dismiss() }
        }
        root.addView(close, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = dp(8); topMargin = dp(8)
        })
        val trash = ImageButton(this).apply {
            setImageResource(R.drawable.ic_delete)
            imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            contentDescription = getString(R.string.delete_this_photo)
            background = null
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener {
                (tag as? Dialog)?.dismiss()
                requestDelete(listOf(photo.uri))
            }
        }
        root.addView(trash, FrameLayout.LayoutParams(-1, dp(64), Gravity.BOTTOM))
        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setContentView(root)
        close.tag = dialog
        trash.tag = dialog
        dialog.window?.setBackgroundDrawableResource(android.R.color.black)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        imagePool.execute {
            val bitmap = runCatching { contentResolver.loadThumbnail(photo.uri, Size(1600, 1600), null) }.getOrNull()
            if (bitmap != null) runOnUiThread { if (!isFinishing && dialog.isShowing) preview.setImageBitmap(bitmap) }
        }
    }

    private inner class FileAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var rows: List<FileRow> = emptyList()

        fun setRows(value: List<FileRow>) {
            rows = value
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = rows.size
        override fun getItemViewType(position: Int): Int = if (rows[position] is FileRow.Heading) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == 0) {
                val heading = text("", 14, true).apply {
                    setTextColor(ink)
                    setPadding(dp(11), dp(10), dp(11), dp(8))
                }
                return FileHeadingHolder(heading)
            }

            val card = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(9), dp(8), dp(9))
                background = rounded(0xFFFFFFFF.toInt(), 14, 0xFFE1E7E4.toInt())
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
            }
            val check = CheckBox(this@MainActivity).apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                buttonTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(brandGreen, 0xFF59645F.toInt())
                )
            }
            val details = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            val name = text("", 14, true).apply { setTextColor(ink); maxLines = 2 }
            val duplicateBadge = TextView(this@MainActivity).apply {
                textSize = 11f
                setTextColor(brandGreen)
                background = rounded(0xFFDCEFE8.toInt(), 8, 0)
                setPadding(dp(7), dp(3), dp(7), dp(3))
            }
            val metadata = text("", 11, false).apply { setTextColor(supporting); maxLines = 2 }
            details.addView(name)
            details.addView(duplicateBadge, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
            details.addView(metadata, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            card.addView(check, LinearLayout.LayoutParams(dp(42), -2))
            card.addView(details, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
            val open = Button(this@MainActivity).apply {
                text = getString(R.string.files_open)
                styleButton(this, 0xFFE2EEEA.toInt(), ink)
                minWidth = dp(64)
                minHeight = dp(42)
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
            card.addView(open, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
            return FileItemHolder(card, check, name, duplicateBadge, metadata, open)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is FileRow.Heading -> (holder as FileHeadingHolder).bind(row)
                is FileRow.Item -> (holder as FileItemHolder).bind(row)
            }
        }

        inner class FileHeadingHolder(private val label: TextView) : RecyclerView.ViewHolder(label) {
            fun bind(row: FileRow.Heading) {
                label.text = row.label
                label.textSize = if (row.section) 14f else 15f
                label.background = if (row.section) rounded(0xFFE2EEEA.toInt(), 12, 0) else rounded(pageColor, 10, 0)
            }
        }

        inner class FileItemHolder(
            view: View,
            private val check: CheckBox,
            private val name: TextView,
            private val duplicateBadge: TextView,
            private val metadata: TextView,
            private val open: Button
        ) : RecyclerView.ViewHolder(view) {
            fun bind(row: FileRow.Item) {
                val scanned = row.file
                name.text = scanned.name
                duplicateBadge.text = getString(R.string.files_duplicate_badge, scanned.duplicateCount)
                val locale = resources.configuration.locales[0]
                val date = if (scanned.modifiedAtMillis > 0) {
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
                        .format(Date(scanned.modifiedAtMillis))
                } else getString(R.string.files_unknown_date)
                metadata.text = getString(
                    R.string.files_size_detail,
                    Formatter.formatShortFileSize(this@MainActivity, scanned.sizeBytes),
                    date,
                    scanned.file.parentFile?.name ?: ""
                )
                check.setOnCheckedChangeListener(null)
                check.isChecked = selectedFiles.contains(scanned.file)
                check.setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedFiles.add(scanned.file) else selectedFiles.remove(scanned.file)
                    updateDeleteButton()
                }
                open.setOnClickListener { openFile(scanned) }
                itemView.setOnClickListener { openFile(scanned) }
            }
        }
    }

    private inner class PhotoAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var rows: List<Row> = emptyList()
            private set
        fun setRows(value: List<Row>) { rows = value; notifyDataSetChanged() }
        override fun getItemViewType(position: Int): Int = if (rows[position] is Row.Heading) 0 else 1
        override fun getItemCount(): Int = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == 0) {
                val label = text("", 14, true).apply { setTextColor(ink); setPadding(dp(10), dp(8), dp(10), dp(8)) }
                return HeaderHolder(label)
            }
            val card = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(6), dp(6), dp(6), dp(9))
                background = rounded(0xFFFFFFFF.toInt(), 14, 0xFFE1E7E4.toInt())
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                    setMargins(dp(4), dp(5), dp(4), dp(5))
                }
            }
            val frame = FrameLayout(this@MainActivity)
            val image = ImageView(this@MainActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFFE8ECE9.toInt())
                background = rounded(0xFFE8ECE9.toInt(), 9, 0)
                clipToOutline = true
            }
            frame.addView(image, FrameLayout.LayoutParams(-1, dp(164)))
            val check = CheckBox(this@MainActivity).apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                gravity = Gravity.CENTER
                buttonTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(0xFF167A63.toInt(), 0xFF59645F.toInt())
                )
                setPadding(dp(9), 0, 0, 0)
                background = rounded(0xCCFFFFFF.toInt(), 10, 0)
            }
            // The selection control stays opposite the recommendation badge.
            frame.addView(check, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.TOP or Gravity.LEFT).apply {
                leftMargin = dp(7); topMargin = dp(7)
            })
            val star = TextView(this@MainActivity).apply {
                text = getString(R.string.best_photo); textSize = 11f; setTextColor(0xFF167A63.toInt())
                background = rounded(0xFFDCEFE8.toInt(), 9, 0)
                setPadding(dp(8), dp(5), dp(8), dp(5)); visibility = View.GONE
            }
            frame.addView(star, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.RIGHT).apply {
                rightMargin = dp(7); topMargin = dp(7)
            })
            val zoom = ImageButton(this@MainActivity).apply {
                setImageResource(R.drawable.ic_zoom)
                imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
                contentDescription = getString(R.string.enlarge_photo)
                background = rounded(0xB3173831.toInt(), 20, 0)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }
            frame.addView(zoom, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.BOTTOM or Gravity.RIGHT).apply {
                rightMargin = dp(7); bottomMargin = dp(7)
            })
            card.addView(frame)
            val name = text("", 12, true).apply { setTextColor(ink); maxLines = 2; setPadding(dp(2), dp(8), dp(2), 0); minHeight = dp(42); gravity = Gravity.START or Gravity.CENTER_VERTICAL }
            card.addView(name)
            val date = text("", 10, false).apply { setTextColor(supporting); setPadding(dp(2), dp(3), dp(2), 0) }
            card.addView(date)
            return PhotoHolder(card, image, check, star, zoom, name, date)
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Heading -> (holder as HeaderHolder).bind(row)
                is Row.Cell -> (holder as PhotoHolder).bind(row)
            }
        }
        inner class HeaderHolder(private val label: TextView) : RecyclerView.ViewHolder(label) {
            fun bind(row: Row.Heading) {
                label.text = row.label
                label.textSize = if (row.section) 14f else 15f
                label.background = if (row.section) rounded(0xFFE2EEEA.toInt(), 12, 0) else rounded(pageColor, 10, 0)
                label.setPadding(dp(11), dp(if (row.section) 10 else 12), dp(11), dp(8))
            }
        }
        inner class PhotoHolder(
            view: View,
            private val image: ImageView,
            private val check: CheckBox,
            private val star: TextView,
            private val zoom: ImageButton,
            private val name: TextView,
            private val date: TextView
        ) : RecyclerView.ViewHolder(view) {
            fun bind(row: Row.Cell) {
                val photo = row.photo
                image.tag = photo.uri.toString()
                image.setImageDrawable(null)
                star.visibility = if (row.recommended) View.VISIBLE else View.GONE
                name.text = photo.name
                zoom.contentDescription = getString(R.string.view_photo_named, photo.name)
                zoom.setOnClickListener { showPhotoPreview(photo) }
            val locale = resources.configuration.locales[0]
            date.text = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale).format(Date(photo.dateSeconds * 1000))
                check.setOnCheckedChangeListener(null)
                check.isChecked = selected.contains(photo.uri)
                (itemView as? LinearLayout)?.background = rounded(
                    0xFFFFFFFF.toInt(), 14,
                    if (check.isChecked) 0xFF167A63.toInt() else 0xFFE1E7E4.toInt(),
                    if (check.isChecked) 2 else 1
                )
                check.setOnCheckedChangeListener { _, checked ->
                    if (checked) selected.add(photo.uri) else selected.remove(photo.uri)
                    (itemView as? LinearLayout)?.background = rounded(
                        0xFFFFFFFF.toInt(), 14,
                        if (checked) 0xFF167A63.toInt() else 0xFFE1E7E4.toInt(),
                        if (checked) 2 else 1
                    )
                    updateDeleteButton()
                }
                imagePool.execute {
                    val bitmap = runCatching { contentResolver.loadThumbnail(photo.uri, Size(320, 320), null) }.getOrNull()
                    if (bitmap != null) {
                        runOnUiThread { if (image.tag == photo.uri.toString()) image.setImageBitmap(bitmap) }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        if (::authRepository.isInitialized) authRepository.close()
        super.onDestroy()
        imagePool.shutdownNow()
    }
}

