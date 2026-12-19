package com.bdrsf.app.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainUiController(
    private val activity: Activity,
    private val onRetryClicked: () -> Unit
) {
    lateinit var mainLayout: RelativeLayout
        private set
    lateinit var webView: WebView
        private set

    private lateinit var splashLayout: FrameLayout
    private lateinit var networkErrorLayout: FrameLayout
    private lateinit var errorSubtitleText: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private var loaderSafetyRunnable: Runnable? = null
    private var loaderHideRunnable: Runnable? = null

    companion object {
        private const val LOADER_PAINT_BUFFER_MS = 400L
        private const val LOADER_MAX_TIMEOUT_MS = 3000L
    }

    private fun isAlive(): Boolean = !activity.isFinishing && !activity.isDestroyed

    fun setupSystemWindows() {
        try {
            WindowCompat.setDecorFitsSystemWindows(activity.window, false)
            @Suppress("DEPRECATION")
            activity.window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            activity.window.navigationBarColor = Color.TRANSPARENT

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activity.window.isNavigationBarContrastEnforced = false
                activity.window.isStatusBarContrastEnforced = false
            }

            val insetsController = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
            insetsController.isAppearanceLightStatusBars = false
            insetsController.isAppearanceLightNavigationBars = false

            @Suppress("DEPRECATION")
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        } catch (_: Exception) {
        }
    }

    fun buildRootView(): RelativeLayout {
        val density = activity.resources.displayMetrics.density

        mainLayout = RelativeLayout(activity).apply {
            layoutParams = RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                RelativeLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.TRANSPARENT)
        }

        ViewCompat.setOnApplyWindowInsetsListener(mainLayout) { view, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(0, 0, 0, ime.bottom)
            insets
        }

        webView = WebView(activity).apply {
            layoutParams = RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                RelativeLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.TRANSPARENT)
        }
        mainLayout.addView(webView)

        networkErrorLayout = buildNetworkErrorView(density)
        mainLayout.addView(networkErrorLayout)

        splashLayout = buildSplashView(density)
        mainLayout.addView(splashLayout)

        return mainLayout
    }

    private fun buildSplashView(density: Float): FrameLayout {
        val layout = FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                RelativeLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#04130F"))
            isClickable = true
            isFocusable = true
        }

        val loaderSizePx = (155 * density).toInt()
        val circularProgressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleLarge).apply {
            layoutParams = FrameLayout.LayoutParams(loaderSizePx, loaderSizePx).apply {
                gravity = Gravity.CENTER
            }
            try {
                @Suppress("DEPRECATION")
                indeterminateDrawable.setColorFilter(Color.parseColor("#FFD700"), PorterDuff.Mode.SRC_IN)
            } catch (_: Exception) {
            }
        }
        layout.addView(circularProgressBar)

        val logoSizePx = (130 * density).toInt()
        val logoImageView = ImageView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(logoSizePx, logoSizePx).apply {
                gravity = Gravity.CENTER
            }
            val logoResId = activity.resources.getIdentifier("ic_logo", "drawable", activity.packageName)
            if (logoResId != 0) setImageResource(logoResId)
        }
        layout.addView(logoImageView)
        return layout
    }

    private fun buildNetworkErrorView(density: Float): FrameLayout {
        val rootOverlay = FrameLayout(activity).apply {
            layoutParams = RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                RelativeLayout.LayoutParams.MATCH_PARENT
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#06231B"), Color.parseColor("#03100C"))
            )
            visibility = View.GONE
            isClickable = true
            isFocusable = true
        }

        val cardBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val padH = (24 * density).toInt()
            val padV = (28 * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#0C352A"), Color.parseColor("#051A14"))
            ).apply {
                cornerRadius = 26f * density
                setStroke((1.5f * density).toInt(), Color.parseColor("#34D399"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER
                val margin = (24 * density).toInt()
                setMargins(margin, 0, margin, 0)
            }
        }

        val iconCircleSize = (76 * density).toInt()
        val iconChamber = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(iconCircleSize, iconCircleSize).apply {
                bottomMargin = (18 * density).toInt()
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1A3B31"))
                setStroke((2f * density).toInt(), Color.parseColor("#FACC15"))
            }
        }

        val statusIcon = ImageView(activity).apply {
            val iconSize = (38 * density).toInt()
            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize).apply {
                gravity = Gravity.CENTER
            }
            setImageResource(android.R.drawable.stat_sys_warning)
            setColorFilter(Color.parseColor("#FACC15"), PorterDuff.Mode.SRC_IN)
        }
        iconChamber.addView(statusIcon)
        cardBox.addView(iconChamber)

        val titleView = TextView(activity).apply {
            text = "নেটওয়ার্ক সংযোগ বিচ্ছিন্ন!"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8 * density).toInt()
            }
        }
        cardBox.addView(titleView)

        errorSubtitleText = TextView(activity).apply {
            text = "আপনার ইন্টারনেট সংযোগ অথবা সার্ভারের সাথে যোগাযোগ করা যাচ্ছে না। অনুগ্রহ করে সংযোগ পরীক্ষা করে আবার চেষ্টা করুন।"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            setLineSpacing(4f * density, 1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (24 * density).toInt()
            }
        }
        cardBox.addView(errorSubtitleText)

        val retryButton = Button(activity).apply {
            text = "পুনরায় চেষ্টা করুন  •  TRY AGAIN"
            isAllCaps = false
            setTextColor(Color.parseColor("#04130F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#FDE68A"), Color.parseColor("#F59E0B"))
            ).apply {
                cornerRadius = 14f * density
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (48 * density).toInt()
            )
            setOnClickListener {
                triggerHaptic("medium")
                onRetryClicked()
            }
        }
        cardBox.addView(retryButton)

        rootOverlay.addView(cardBox)
        return rootOverlay
    }

    fun isNetworkErrorVisible(): Boolean =
        ::networkErrorLayout.isInitialized && networkErrorLayout.visibility == View.VISIBLE

    fun showNetworkError(reason: String) {
        if (!::networkErrorLayout.isInitialized || !isAlive()) return
        activity.runOnUiThread {
            if (!isAlive()) return@runOnUiThread
            hideLoader(immediate = true)
            errorSubtitleText.text = reason.ifBlank {
                "ইন্টারনেট সংযোগ অথবা সার্ভারের সাথে যোগাযোগ বিচ্ছিন্ন হয়েছে। অনুগ্রহ করে আবার চেষ্টা করুন।"
            }
            if (networkErrorLayout.visibility != View.VISIBLE) {
                networkErrorLayout.alpha = 0f
                networkErrorLayout.visibility = View.VISIBLE
                networkErrorLayout.animate().alpha(1f).setDuration(220L).start()
            }
        }
    }

    fun hideNetworkError() {
        if (!::networkErrorLayout.isInitialized || !isAlive()) return
        activity.runOnUiThread {
            if (!isAlive()) return@runOnUiThread
            networkErrorLayout.animate().cancel()
            networkErrorLayout.visibility = View.GONE
        }
    }

    fun showLoader() {
        if (!::splashLayout.isInitialized || !isAlive()) return
        activity.runOnUiThread {
            if (!isAlive()) return@runOnUiThread
            loaderHideRunnable?.let { uiHandler.removeCallbacks(it) }
            loaderSafetyRunnable?.let { uiHandler.removeCallbacks(it) }

            splashLayout.animate().cancel()
            if (splashLayout.visibility != View.VISIBLE) {
                splashLayout.alpha = 0f
                splashLayout.visibility = View.VISIBLE
                splashLayout.animate().alpha(1f).setDuration(130L).start()
            } else {
                splashLayout.alpha = 1f
            }

            val safetyTask = Runnable { hideLoader(immediate = false) }
            loaderSafetyRunnable = safetyTask
            uiHandler.postDelayed(safetyTask, LOADER_MAX_TIMEOUT_MS)
        }
    }

    fun hideLoader(immediate: Boolean = false) {
        if (!::splashLayout.isInitialized || !isAlive()) return
        activity.runOnUiThread {
            if (!isAlive()) return@runOnUiThread
            loaderSafetyRunnable?.let { uiHandler.removeCallbacks(it) }
            loaderHideRunnable?.let { uiHandler.removeCallbacks(it) }

            val fadeOutTask = Runnable {
                if (splashLayout.visibility == View.VISIBLE) {
                    splashLayout.animate()
                        .alpha(0f)
                        .setDuration(260L)
                        .withEndAction { splashLayout.visibility = View.GONE }
                        .start()
                }
            }

            if (immediate) fadeOutTask.run() else {
                loaderHideRunnable = fadeOutTask
                uiHandler.postDelayed(fadeOutTask, LOADER_PAINT_BUFFER_MS)
            }
        }
    }

    fun setSystemBars(lightIcons: Boolean) {
        if (!isAlive()) return
        try {
            @Suppress("DEPRECATION")
            activity.window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            activity.window.navigationBarColor = Color.TRANSPARENT
            val insetsController = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
            insetsController.isAppearanceLightStatusBars = lightIcons
            insetsController.isAppearanceLightNavigationBars = lightIcons
        } catch (_: Exception) {
        }
    }

    fun triggerHaptic(type: String) {
        try {
            when (type.lowercase()) {
                "light" -> mainLayout.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                "medium" -> mainLayout.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                "heavy" -> mainLayout.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                "error", "warning" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        mainLayout.performHapticFeedback(HapticFeedbackConstants.REJECT)
                    } else {
                        mainLayout.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    }
                }
                else -> mainLayout.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        } catch (_: Exception) {
        }
    }

    fun destroy() {
        loaderSafetyRunnable?.let { uiHandler.removeCallbacks(it) }
        loaderHideRunnable?.let { uiHandler.removeCallbacks(it) }
    }
}
