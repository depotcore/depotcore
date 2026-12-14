package io.github.depotcore.amphora

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.text.method.SingleLineTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.github.depotcore.launch.offline.OfflineSteamIdentity
import io.github.depotcore.steam.SteamCredentials
import io.github.depotcore.steam.SteamGuardAuthenticator
import io.github.depotcore.steam.SteamSessionManager
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/**
 * Non-exported Steam setup / account overlay launched only via `PluginInfo.setupIntent`.
 *
 * Matches Amphora's dark architectural palette (`COLOR_SURFACE`, 1dp hairlines, fired-clay accent)
 * with plain Android Views + `GradientDrawable` (zero Compose/Material3 bloat). Supports QR code
 * login (default, passwordless) and account-name + password + Steam Guard (mobile approval / TOTP
 * / email code). Credentials remain strictly inside this companion APK's Keystore vault.
 */
class SteamSetupActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()

    @Volatile private var activeQr: SteamSessionManager.ActiveQrLogin? = null

    @Volatile private var pendingGuardCode: CompletableFuture<String>? = null

    @Volatile private var credentialsFuture: CompletableFuture<SteamCredentials>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val vault = SteamPluginService.sharedVault(this)
        val approvals = SteamPluginService.sharedHostApprovals(this)
        val sessionManager = SteamPluginService.sharedSessionManager(applicationContext)
        val callerUid = intent.getIntExtra(EXTRA_CALLER_UID, -1)
        val isWide = resources.configuration.smallestScreenWidthDp >= 600

        val root = FrameLayout(this).apply {
            setBackgroundColor(COLOR_SCRIM)
            setOnClickListener {
                setResult(RESULT_CANCELED)
                finish()
            }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(COLOR_SURFACE, COLOR_HAIRLINE, radiusDp = 16)
            setPadding(dp(20), dp(20), dp(20), dp(20))
            isClickable = true
        }

        // Header row: overline + title + close button
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(
            TextView(this).apply {
                text = getString(R.string.setup_overline)
                setTextColor(COLOR_ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                letterSpacing = 0.08f
            },
        )
        titleCol.addView(
            TextView(this).apply {
                text = getString(R.string.setup_title)
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(0, dp(2), 0, 0)
            },
        )
        headerRow.addView(titleCol)
        headerRow.addView(
            TextView(this).apply {
                text = "✕"
                setTextColor(COLOR_TEXT_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER
                background = roundedBox(COLOR_SURFACE_RAISED, COLOR_HAIRLINE, radiusDp = 8)
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
                setOnClickListener {
                    setResult(RESULT_CANCELED)
                    finish()
                }
            },
        )
        card.addView(headerRow)

        val pkg = if (callerUid >= 0) packageManager.getNameForUid(callerUid) ?: callerUid.toString() else "?"
        val existing = vault.load()
        val subtitleText = buildString {
            if (existing != null) {
                append(getString(R.string.setup_signed_in, existing.displayName))
                append(" · ")
            }
            append(getString(R.string.setup_caller, pkg))
        }
        card.addView(
            TextView(this).apply {
                text = subtitleText
                setTextColor(COLOR_TEXT_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(6), 0, dp(14))
            },
        )

        val needsHostApproval = callerUid > 0 && !approvals.isApproved(callerUid)
        if (needsHostApproval) {
            buildHostApprovalCard(card, callerUid, approvals, existing != null)
        } else if (existing != null) {
            buildSignedInContent(card, existing, sessionManager, approvals)
        } else {
            buildSignInContent(card, sessionManager)
        }

        // Non-official disclosure footer
        card.addView(
            TextView(this).apply {
                text = getString(R.string.setup_disclaimer)
                setTextColor(COLOR_TEXT_FAINT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(dp(2), dp(12), dp(2), 0)
            },
        )

        val scroll = ScrollView(this).apply {
            isFillViewport = false
            addView(
                card,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        val params = FrameLayout.LayoutParams(
            if (isWide) dp(420) else ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            if (isWide) Gravity.CENTER else Gravity.BOTTOM,
        ).apply {
            setMargins(dp(16), dp(16), dp(16), dp(16))
        }
        root.addView(scroll, params)
        setContentView(root)

        window.insetsController?.apply {
            hide(WindowInsets.Type.statusBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun buildHostApprovalCard(
        card: LinearLayout,
        callerUid: Int,
        approvals: HostApprovals,
        alreadySignedIn: Boolean,
    ) {
        val packages = approvals.describeCaller(callerUid)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_ACCENT, radiusDp = 12)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        box.addView(
            TextView(this).apply {
                text = getString(R.string.setup_host_auth_title)
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
        )
        box.addView(
            TextView(this).apply {
                text = getString(R.string.setup_host_auth_body)
                setTextColor(COLOR_TEXT_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(6), 0, dp(10))
            },
        )
        for (info in packages) {
            box.addView(
                TextView(this).apply {
                    text = getString(
                        R.string.setup_host_entry_detail,
                        info.label,
                        info.packageName,
                        HostApprovals.formatShortFingerprint(info.certSha256),
                    )
                    setTextColor(COLOR_TEXT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.MONOSPACE
                    background = roundedBox(COLOR_SURFACE_RAISED, COLOR_HAIRLINE, radiusDp = 8)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                },
                fullWidthParams(bottomMarginDp = 8),
            )
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
        }
        val denyBtn = actionButton(
            label = getString(R.string.setup_host_auth_deny),
            fill = Color.TRANSPARENT,
            stroke = COLOR_HAIRLINE_STRONG,
            textColor = COLOR_TEXT_MUTED,
        ) {
            setResult(RESULT_CANCELED)
            finish()
        }
        val allowBtn = actionButton(
            label = getString(R.string.setup_host_auth_allow),
            fill = COLOR_ACCENT,
            stroke = COLOR_ACCENT,
            textColor = COLOR_CANVAS,
            bold = true,
        ) {
            approvals.approveUid(callerUid)
            if (alreadySignedIn) {
                setResult(RESULT_OK)
                finish()
            } else {
                recreate()
            }
        }.apply {
            filterTouchesWhenObscured = true
        }
        buttons.addView(
            denyBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            },
        )
        buttons.addView(allowBtn)
        box.addView(buttons, fullWidthParams())
        card.addView(box, fullWidthParams())
    }

    private fun buildSignedInContent(
        card: LinearLayout,
        credentials: SteamCredentials,
        sessionManager: SteamSessionManager,
        approvals: HostApprovals,
    ) {
        val accountBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_HAIRLINE_STRONG, radiusDp = 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        accountBox.addView(
            TextView(this).apply {
                text = credentials.displayName
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
        )
        if (credentials.steamId64 > 0L) {
            accountBox.addView(
                TextView(this).apply {
                    text = getString(R.string.setup_account_id, credentials.steamId64)
                    setTextColor(COLOR_TEXT_MUTED)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.MONOSPACE
                    setPadding(0, dp(4), 0, 0)
                },
            )
        }
        card.addView(accountBox, fullWidthParams())

        addDivider(card)

        // Steam runtime mode selector (Headless Online | Offline Lightweight | Direct)
        val runtimePrefs = SteamPluginService.sharedRuntimePrefs(this)
        card.addView(fieldLabel(getString(R.string.setup_runtime_mode_label)))
        val modeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_HAIRLINE, radiusDp = 10)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val modeDesc = TextView(this).apply {
            setTextColor(COLOR_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(2), dp(8), dp(2), 0)
        }
        val overlayRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_HAIRLINE, radiusDp = 10)
            setPadding(dp(12), dp(10), dp(10), dp(10))
        }
        val overlayTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        overlayTextCol.addView(
            TextView(this).apply {
                text = getString(R.string.setup_offline_overlay_title)
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
        )
        overlayTextCol.addView(
            TextView(this).apply {
                text = getString(R.string.setup_offline_overlay_desc)
                setTextColor(COLOR_TEXT_FAINT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, dp(2), 0, 0)
            },
        )
        val overlayToggle = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        fun renderOverlayToggle(enabled: Boolean) {
            overlayToggle.text = getString(if (enabled) R.string.setup_toggle_on else R.string.setup_toggle_off)
            overlayToggle.setTextColor(if (enabled) COLOR_CANVAS else COLOR_TEXT_MUTED)
            overlayToggle.typeface =
                if (enabled) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
            overlayToggle.background = if (enabled) {
                roundedBox(COLOR_ACCENT, COLOR_ACCENT, radiusDp = 8)
            } else {
                roundedBox(COLOR_SURFACE_RAISED, COLOR_HAIRLINE_STRONG, radiusDp = 8)
            }
        }
        renderOverlayToggle(runtimePrefs.spoofOverlayEnabled)
        val toggleOverlay: (View) -> Unit = {
            val next = !runtimePrefs.spoofOverlayEnabled
            runtimePrefs.spoofOverlayEnabled = next
            renderOverlayToggle(next)
        }
        overlayRow.setOnClickListener(toggleOverlay)
        overlayToggle.setOnClickListener(toggleOverlay)
        overlayRow.addView(overlayTextCol)
        overlayRow.addView(overlayToggle)

        // Optional offline GBE identity override (defaults to the signed-in Steam account).
        val identityBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_HAIRLINE, radiusDp = 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        identityBox.addView(
            TextView(this).apply {
                text = getString(R.string.setup_offline_identity_title)
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
        )
        identityBox.addView(
            TextView(this).apply {
                text = getString(R.string.setup_offline_identity_desc)
                setTextColor(COLOR_TEXT_FAINT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, dp(2), 0, dp(8))
            },
        )
        val offlineNameInput = styledInput(
            hintText = getString(R.string.setup_offline_name_hint, credentials.displayName),
            inputTypeFlags = InputType.TYPE_CLASS_TEXT,
            password = false,
        ).apply {
            setText(runtimePrefs.customOfflineAccountName.orEmpty())
        }
        val offlineIdInput = styledInput(
            hintText = getString(R.string.setup_offline_steamid_hint, credentials.steamId64),
            inputTypeFlags = InputType.TYPE_CLASS_NUMBER,
            password = false,
        ).apply {
            setText(runtimePrefs.customOfflineSteamId64?.let { String.format(Locale.ROOT, "%d", it) }.orEmpty())
        }
        val identityWarn = TextView(this).apply {
            setTextColor(COLOR_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(2), dp(6), dp(2), 0)
            visibility = View.GONE
        }
        val identityError = TextView(this).apply {
            setTextColor(COLOR_DANGER)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(2), dp(6), dp(2), 0)
            visibility = View.GONE
        }
        fun refreshIdentityNotice(parsedId: Long?) {
            val mismatch = parsedId != null && credentials.steamId64 > 0L && parsedId != credentials.steamId64
            if (mismatch) {
                identityWarn.text = getString(R.string.setup_offline_steamid_mismatch_warn)
                identityWarn.visibility = View.VISIBLE
            } else {
                identityWarn.visibility = View.GONE
            }
        }
        fun saveOfflineIdentity(): Boolean {
            val rawId = offlineIdInput.text?.toString()?.trim().orEmpty()
            val parsedId = if (rawId.isEmpty()) {
                null
            } else {
                OfflineSteamIdentity.parseSteamId64(rawId) ?: run {
                    identityError.text = getString(R.string.setup_offline_steamid_invalid)
                    identityError.visibility = View.VISIBLE
                    return false
                }
            }
            identityError.visibility = View.GONE
            runtimePrefs.customOfflineAccountName = offlineNameInput.text?.toString()
            runtimePrefs.customOfflineSteamId64 = parsedId
            refreshIdentityNotice(parsedId)
            return true
        }
        refreshIdentityNotice(runtimePrefs.customOfflineSteamId64)
        identityBox.addView(fieldLabel(getString(R.string.setup_offline_name_label)))
        identityBox.addView(offlineNameInput, fullWidthParams(bottomMarginDp = 8))
        identityBox.addView(fieldLabel(getString(R.string.setup_offline_steamid_label)))
        identityBox.addView(offlineIdInput, fullWidthParams())
        identityBox.addView(identityError, fullWidthParams())
        identityBox.addView(identityWarn, fullWidthParams())
        val identityActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
        }
        identityActions.addView(
            actionButton(
                label = getString(R.string.setup_offline_identity_random),
                fill = Color.TRANSPARENT,
                stroke = COLOR_HAIRLINE_STRONG,
                textColor = COLOR_TEXT_MUTED,
            ) {
                val rnd = OfflineSteamIdentity.randomOfflineSteamId64()
                offlineIdInput.setText(String.format(Locale.ROOT, "%d", rnd))
                saveOfflineIdentity()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            },
        )
        identityActions.addView(
            actionButton(
                label = getString(R.string.setup_offline_identity_reset),
                fill = Color.TRANSPARENT,
                stroke = COLOR_HAIRLINE_STRONG,
                textColor = COLOR_TEXT_MUTED,
            ) {
                offlineNameInput.setText("")
                offlineIdInput.setText("")
                saveOfflineIdentity()
            },
        )
        identityBox.addView(identityActions, fullWidthParams())

        val modeOptions = listOf(
            Triple(SteamRuntimeMode.ONLINE_DOCKHOST, R.string.setup_mode_online, R.string.setup_mode_online_desc),
            Triple(SteamRuntimeMode.OFFLINE_COLDCLIENT, R.string.setup_mode_offline, R.string.setup_mode_offline_desc),
            Triple(SteamRuntimeMode.DIRECT, R.string.setup_mode_direct, R.string.setup_mode_direct_desc),
        )
        val modeButtons = ArrayList<Pair<SteamRuntimeMode, TextView>>()
        fun updateModeUi(selected: SteamRuntimeMode) {
            runtimePrefs.mode = selected
            for ((m, btn) in modeButtons) {
                val active = m == selected
                btn.background = if (active) {
                    roundedBox(COLOR_SURFACE_RAISED, COLOR_HAIRLINE_STRONG, radiusDp = 8)
                } else {
                    null
                }
                btn.setTextColor(if (active) COLOR_TEXT else COLOR_TEXT_MUTED)
                btn.typeface = if (active) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
            }
            val descRes = modeOptions.first { it.first == selected }.third
            modeDesc.text = getString(descRes)
            val offlineVis = if (selected == SteamRuntimeMode.OFFLINE_COLDCLIENT) View.VISIBLE else View.GONE
            overlayRow.visibility = offlineVis
            identityBox.visibility = offlineVis
        }
        for ((mode, labelRes, _) in modeOptions) {
            val btn = TextView(this).apply {
                text = getString(labelRes)
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(6), dp(8), dp(6), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { updateModeUi(mode) }
            }
            modeButtons += mode to btn
            modeBar.addView(btn)
        }
        updateModeUi(runtimePrefs.mode)
        card.addView(modeBar, fullWidthParams())
        card.addView(modeDesc, fullWidthParams())
        card.addView(
            overlayRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )
        card.addView(
            identityBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )

        val approvedList = approvals.listApproved()
        if (approvedList.isNotEmpty()) {
            addDivider(card)
            card.addView(fieldLabel(getString(R.string.setup_approved_hosts_label)))
            val hostsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            for (host in approvedList) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_HAIRLINE, radiusDp = 10)
                    setPadding(dp(12), dp(8), dp(10), dp(8))
                }
                val infoCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                infoCol.addView(
                    TextView(this).apply {
                        text = getString(R.string.setup_host_entry_title, host.label, host.packageName)
                        setTextColor(COLOR_TEXT)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    },
                )
                infoCol.addView(
                    TextView(this).apply {
                        text = host.shortFingerprint()
                        setTextColor(COLOR_TEXT_FAINT)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        typeface = Typeface.MONOSPACE
                    },
                )
                row.addView(infoCol)
                row.addView(
                    actionButton(
                        label = getString(R.string.setup_host_revoke),
                        fill = Color.TRANSPARENT,
                        stroke = COLOR_DANGER_SOFT,
                        textColor = COLOR_DANGER,
                    ) {
                        approvals.revokePackage(host.packageName)
                        recreate()
                    },
                )
                hostsBox.addView(row, fullWidthParams(bottomMarginDp = 6))
            }
            card.addView(hostsBox, fullWidthParams())
        }

        addDivider(card)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lateinit var signOutBtn: TextView
        signOutBtn = actionButton(
            label = getString(R.string.setup_sign_out),
            fill = Color.TRANSPARENT,
            stroke = COLOR_DANGER_SOFT,
            textColor = COLOR_DANGER,
        ) {
            signOutBtn.isEnabled = false
            signOutBtn.alpha = 0.65f
            signOutBtn.text = getString(R.string.setup_signing_out)
            worker.execute {
                sessionManager.signOut()
                SteamPluginService.invalidateCaches()
                runOnUiThread {
                    if (!isFinishing) {
                        setResult(RESULT_OK)
                        finish()
                    }
                }
            }
        }
        actions.addView(signOutBtn)
        actions.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        actions.addView(
            actionButton(
                label = getString(R.string.setup_done),
                fill = COLOR_ACCENT,
                stroke = COLOR_ACCENT,
                textColor = COLOR_CANVAS,
                bold = true,
            ) {
                if (runtimePrefs.mode == SteamRuntimeMode.OFFLINE_COLDCLIENT && !saveOfflineIdentity()) {
                    return@actionButton
                }
                setResult(RESULT_OK)
                finish()
            },
        )
        card.addView(actions, fullWidthParams())
    }

    private fun buildSignInContent(card: LinearLayout, sessionManager: SteamSessionManager) {
        // Segmented tab row: QR Code (default) | Password
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_HAIRLINE, radiusDp = 10)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val qrTab = TextView(this).apply {
            text = getString(R.string.setup_tab_qr)
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val pwdTab = TextView(this).apply {
            text = getString(R.string.setup_tab_password)
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tabBar.addView(qrTab)
        tabBar.addView(pwdTab)
        card.addView(tabBar, fullWidthParams(bottomMarginDp = 14))

        // Shared error line
        val errorView = TextView(this).apply {
            setTextColor(COLOR_DANGER)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(2), dp(6), dp(2), dp(4))
            visibility = View.GONE
        }

        // --- QR Container ---
        val qrContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val qrFrame = FrameLayout(this).apply {
            background = roundedBox(Color.WHITE, COLOR_HAIRLINE_STRONG, radiusDp = 12)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(208), dp(208)).apply {
                bottomMargin = dp(12)
            }
        }
        val qrImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        qrFrame.addView(qrImage)
        qrContainer.addView(qrFrame)

        val qrStatus = TextView(this).apply {
            text = getString(R.string.setup_qr_loading)
            setTextColor(COLOR_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, dp(4), dp(10))
        }
        qrContainer.addView(qrStatus)

        val qrRefreshBtn = actionButton(
            label = getString(R.string.setup_qr_refresh),
            fill = COLOR_SURFACE_RAISED,
            stroke = COLOR_HAIRLINE_STRONG,
            textColor = COLOR_TEXT,
        ) {}
        qrContainer.addView(qrRefreshBtn)

        fun startQrSession() {
            activeQr?.cancel()
            errorView.visibility = View.GONE
            qrStatus.text = getString(R.string.setup_qr_loading)
            qrImage.setImageBitmap(null)
            val login = sessionManager.startQrAuth(
                onChallengeUrl = { url ->
                    val bmp = renderQrBitmap(url, dp(188))
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        qrImage.setImageBitmap(bmp)
                        qrStatus.text = getString(R.string.setup_qr_prompt)
                    }
                },
                onError = { err ->
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        errorView.text = formatAuthError(err)
                        errorView.visibility = View.VISIBLE
                    }
                },
            )
            activeQr = login
            login.result.whenComplete { creds, _ ->
                if (creds != null) {
                    SteamPluginService.invalidateCaches()
                    runOnUiThread {
                        if (!isFinishing) {
                            setResult(RESULT_OK)
                            finish()
                        }
                    }
                }
            }
        }
        qrRefreshBtn.setOnClickListener { startQrSession() }

        // --- Password + Steam Guard Container ---
        val pwdContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        pwdContainer.addView(fieldLabel(getString(R.string.setup_username_label)))
        val usernameInput = styledInput(
            hintText = getString(R.string.setup_username_hint),
            inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            password = false,
        )
        pwdContainer.addView(usernameInput, fullWidthParams(bottomMarginDp = 12))

        var pwdVisible = false
        val pwdLabelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(6))
        }
        pwdLabelRow.addView(
            TextView(this).apply {
                text = getString(R.string.setup_password_label)
                setTextColor(COLOR_TEXT_FAINT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                letterSpacing = 0.08f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        val togglePwd = TextView(this).apply {
            text = getString(R.string.setup_show)
            setTextColor(COLOR_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        pwdLabelRow.addView(togglePwd)
        pwdContainer.addView(pwdLabelRow, fullWidthParams())

        val passwordInput = styledInput(
            hintText = getString(R.string.setup_password_hint),
            inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            password = true,
        )
        togglePwd.setOnClickListener {
            pwdVisible = !pwdVisible
            val pos = passwordInput.selectionEnd
            passwordInput.transformationMethod = if (pwdVisible) {
                SingleLineTransformationMethod.getInstance()
            } else {
                PasswordTransformationMethod.getInstance()
            }
            passwordInput.typeface = Typeface.MONOSPACE
            if (pos >= 0) passwordInput.setSelection(pos)
            togglePwd.text = getString(if (pwdVisible) R.string.setup_hide else R.string.setup_show)
        }
        pwdContainer.addView(passwordInput, fullWidthParams())

        // Steam Guard inline section (hidden until challenged)
        val guardSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(12), 0, 0)
        }
        val guardLabel = fieldLabel(getString(R.string.setup_guard_totp_label))
        val guardInput = styledInput(
            hintText = getString(R.string.setup_guard_code_hint),
            inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS,
            password = false,
        )
        val guardConfirmStatus = TextView(this).apply {
            text = getString(R.string.setup_guard_device_confirm)
            setTextColor(COLOR_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            visibility = View.GONE
            setPadding(dp(2), dp(6), dp(2), dp(6))
        }
        val guardSubmitBtn = actionButton(
            label = getString(R.string.setup_guard_submit),
            fill = COLOR_ACCENT,
            stroke = COLOR_ACCENT,
            textColor = COLOR_CANVAS,
            bold = true,
        ) {
            val code = guardInput.text.toString().trim()
            if (code.isNotEmpty()) {
                pendingGuardCode?.complete(code)
                guardInput.setText("")
            }
        }
        guardSection.addView(guardConfirmStatus)
        guardSection.addView(guardLabel)
        guardSection.addView(guardInput, fullWidthParams(bottomMarginDp = 10))
        guardSection.addView(guardSubmitBtn, fullWidthParams())
        pwdContainer.addView(guardSection, fullWidthParams())

        addDivider(pwdContainer)

        val signInRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        lateinit var signInBtn: TextView
        signInBtn = actionButton(
            label = getString(R.string.setup_sign_in),
            fill = COLOR_ACCENT,
            stroke = COLOR_ACCENT,
            textColor = COLOR_CANVAS,
            bold = true,
        ) {
            val user = usernameInput.text.toString().trim()
            val pwd = passwordInput.text.toString()
            if (user.isEmpty() || pwd.isEmpty()) {
                errorView.text = getString(R.string.setup_credentials_required)
                errorView.visibility = View.VISIBLE
                return@actionButton
            }
            errorView.visibility = View.GONE
            signInBtn.isEnabled = false
            signInBtn.alpha = 0.65f
            signInBtn.text = getString(R.string.setup_signing_in)

            val authenticator = object : SteamGuardAuthenticator {
                override fun getDeviceCode(previousCodeWasIncorrect: Boolean): CompletableFuture<String> =
                    promptGuardCode(getString(R.string.setup_guard_totp_label), previousCodeWasIncorrect)

                override fun getEmailCode(
                    emailDomain: String,
                    previousCodeWasIncorrect: Boolean,
                ): CompletableFuture<String> = promptGuardCode(
                    getString(R.string.setup_guard_email_label, emailDomain),
                    previousCodeWasIncorrect,
                )

                override fun acceptDeviceConfirmation(): CompletableFuture<Boolean> {
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        guardSection.visibility = View.VISIBLE
                        guardConfirmStatus.visibility = View.VISIBLE
                        guardLabel.visibility = View.GONE
                        guardInput.visibility = View.GONE
                        guardSubmitBtn.visibility = View.GONE
                    }
                    return CompletableFuture.completedFuture(true)
                }

                private fun promptGuardCode(label: String, wrongBefore: Boolean): CompletableFuture<String> {
                    val codeFuture = CompletableFuture<String>()
                    pendingGuardCode = codeFuture
                    runOnUiThread {
                        if (isFinishing) {
                            codeFuture.cancel(true)
                            return@runOnUiThread
                        }
                        guardSection.visibility = View.VISIBLE
                        guardConfirmStatus.visibility = View.GONE
                        guardLabel.text = label
                        guardLabel.visibility = View.VISIBLE
                        guardInput.visibility = View.VISIBLE
                        guardSubmitBtn.visibility = View.VISIBLE
                        if (wrongBefore) {
                            errorView.text = getString(R.string.setup_guard_wrong_code)
                            errorView.visibility = View.VISIBLE
                        }
                        guardInput.requestFocus()
                    }
                    return codeFuture
                }
            }

            val loginFuture = sessionManager.startCredentialsAuth(user, pwd, authenticator)
            credentialsFuture = loginFuture
            loginFuture.whenComplete { creds, err ->
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    if (creds != null) {
                        SteamPluginService.invalidateCaches()
                        setResult(RESULT_OK)
                        finish()
                    } else if (err != null) {
                        val root = SteamSessionManager.unwrapCause(err)
                        signInBtn.isEnabled = true
                        signInBtn.alpha = 1f
                        signInBtn.text = getString(R.string.setup_sign_in)
                        guardSection.visibility = View.GONE
                        errorView.text = formatAuthError(root)
                        errorView.visibility = View.VISIBLE
                    }
                }
            }
        }
        signInRow.addView(signInBtn)
        pwdContainer.addView(signInRow, fullWidthParams())

        card.addView(qrContainer, fullWidthParams())
        card.addView(pwdContainer, fullWidthParams())
        card.addView(errorView)

        fun selectTab(useQr: Boolean) {
            errorView.visibility = View.GONE
            if (useQr) {
                qrTab.background = roundedBox(COLOR_SURFACE_RAISED, COLOR_HAIRLINE_STRONG, radiusDp = 8)
                qrTab.setTextColor(COLOR_TEXT)
                qrTab.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                pwdTab.background = null
                pwdTab.setTextColor(COLOR_TEXT_MUTED)
                pwdTab.typeface = Typeface.DEFAULT
                qrContainer.visibility = View.VISIBLE
                pwdContainer.visibility = View.GONE
                cancelPendingPasswordAuth()
                startQrSession()
            } else {
                activeQr?.cancel()
                activeQr = null
                pwdTab.background = roundedBox(COLOR_SURFACE_RAISED, COLOR_HAIRLINE_STRONG, radiusDp = 8)
                pwdTab.setTextColor(COLOR_TEXT)
                pwdTab.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                qrTab.background = null
                qrTab.setTextColor(COLOR_TEXT_MUTED)
                qrTab.typeface = Typeface.DEFAULT
                qrContainer.visibility = View.GONE
                pwdContainer.visibility = View.VISIBLE
            }
        }

        qrTab.setOnClickListener { selectTab(useQr = true) }
        pwdTab.setOnClickListener { selectTab(useQr = false) }
        selectTab(useQr = true)
    }

    private fun cancelPendingPasswordAuth() {
        pendingGuardCode?.cancel(true)
        pendingGuardCode = null
        credentialsFuture?.cancel(true)
        credentialsFuture = null
    }

    private fun formatAuthError(err: Throwable): String = when {
        SteamSessionManager.isRateLimited(err) -> getString(R.string.setup_error_rate_limit)
        SteamSessionManager.isExpired(err) -> getString(R.string.setup_error_expired)
        else -> getString(R.string.setup_error_auth, err.message ?: err.javaClass.simpleName)
    }

    private fun fieldLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(COLOR_TEXT_FAINT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.MONOSPACE
        letterSpacing = 0.08f
        setPadding(dp(2), 0, dp(2), dp(6))
    }

    private fun styledInput(hintText: String, inputTypeFlags: Int, password: Boolean): EditText = EditText(this).apply {
        hint = hintText
        setTextColor(COLOR_TEXT)
        setHintTextColor(COLOR_TEXT_FAINT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.MONOSPACE
        inputType = inputTypeFlags
        maxLines = 1
        if (password) {
            transformationMethod = PasswordTransformationMethod.getInstance()
        } else {
            setSingleLine(true)
        }
        setPadding(dp(12), dp(11), dp(12), dp(11))
        background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_HAIRLINE_STRONG, radiusDp = 10)
        setOnFocusChangeListener { _, focused ->
            background = roundedBox(
                COLOR_SURFACE_SUNKEN,
                if (focused) COLOR_ACCENT_FOCUS else COLOR_HAIRLINE_STRONG,
                radiusDp = 10,
            )
        }
    }

    private fun addDivider(parent: LinearLayout) {
        parent.addView(
            View(this).apply { setBackgroundColor(COLOR_HAIRLINE) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(16)
                bottomMargin = dp(14)
            },
        )
    }

    override fun onDestroy() {
        activeQr?.cancel()
        cancelPendingPasswordAuth()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun actionButton(
        label: String,
        fill: Int,
        stroke: Int,
        textColor: Int,
        bold: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(10), dp(16), dp(10))
        background = roundedBox(fill, stroke, radiusDp = 10)
        setOnClickListener { onClick() }
    }

    private fun roundedBox(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fill)
        setStroke(dp(1), stroke)
    }

    private fun fullWidthParams(topMarginDp: Int = 0, bottomMarginDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(topMarginDp)
            bottomMargin = dp(bottomMarginDp)
        }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        const val EXTRA_CALLER_UID = "caller_uid"

        // Amphora design tokens (mirrors :ui Color.kt & amphora-plugin-itch)
        private const val COLOR_SCRIM = 0x990B0C0E.toInt()
        private const val COLOR_CANVAS = 0xFF0B0C0E.toInt()
        private const val COLOR_SURFACE = 0xFF131518.toInt()
        private const val COLOR_SURFACE_RAISED = 0xFF1B1E22.toInt()
        private const val COLOR_SURFACE_SUNKEN = 0xFF0E1012.toInt()
        private const val COLOR_HAIRLINE = 0x17FFFFFF
        private const val COLOR_HAIRLINE_STRONG = 0x26FFFFFF
        private const val COLOR_ACCENT = 0xFFF2784B.toInt()
        private const val COLOR_ACCENT_FOCUS = 0x73F2784B
        private const val COLOR_TEXT = 0xFFF0F2F5.toInt()
        private const val COLOR_TEXT_MUTED = 0xFF9AA1AC.toInt()
        private const val COLOR_TEXT_FAINT = 0xFF6B7280.toInt()
        private const val COLOR_DANGER = 0xFFF05D5E.toInt()
        private const val COLOR_DANGER_SOFT = 0x4DF05D5E

        internal fun renderQrBitmap(content: String, sizePx: Int): Bitmap {
            val hints = mapOf(EncodeHintType.MARGIN to 1)
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val pixels = IntArray(sizePx * sizePx) { idx ->
                val x = idx % sizePx
                val y = idx / sizePx
                if (matrix.get(x, y)) COLOR_CANVAS else Color.WHITE
            }
            return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
        }
    }
}
