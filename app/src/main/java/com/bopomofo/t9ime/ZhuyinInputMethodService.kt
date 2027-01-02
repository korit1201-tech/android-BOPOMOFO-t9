package com.bopomofo.t9ime

import android.annotation.SuppressLint
import com.bopomofo.t9ime.ui.FontCache
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.hardware.input.InputManager
import android.view.InputDevice
import android.content.res.Configuration
import androidx.core.content.ContextCompat
import com.bopomofo.t9ime.engine.ChineseConverter
import com.bopomofo.t9ime.engine.ClipboardHistoryManager
import com.bopomofo.t9ime.engine.ComposingCommit
import com.bopomofo.t9ime.data.PreferencesRepository
import com.bopomofo.t9ime.engine.DictEntry
import com.bopomofo.t9ime.engine.EmojiKaomojiManager
import com.bopomofo.t9ime.engine.KeyNeighbors
import com.bopomofo.t9ime.engine.SnippetManager
import com.bopomofo.t9ime.engine.ZhuyinT9Engine
import com.bopomofo.t9ime.util.debugLog
import com.bopomofo.t9ime.theme.AppTheme
import com.bopomofo.t9ime.theme.ThemeManager
import com.bopomofo.t9ime.ui.KeyLabelHelper
import com.bopomofo.t9ime.ui.SymbolPanelController
import com.bopomofo.t9ime.ui.SwipeKeyButton

/**
 * 繁體注音 12 鍵 Android 輸入法服務（完整進階版）
 */
class ZhuyinInputMethodService : InputMethodService() {

    companion object {
        /** 停手多久（ms）後才補按偏糾錯候選 */
        private const val SLIP_CORRECTION_IDLE_MS = 300L
        private const val MAX_CANDIDATES_DISPLAY = 20
        private const val CANDIDATE_BAR_PADDING_PX = 32
        private const val CANDIDATE_BAR_PADDING_VERTICAL_PX = 16
        private const val MAX_PHYSICAL_PAGE_SIZE = 9 // 實體鍵盤數字鍵 1~9 選字上限，絕不可超過 9
        private const val KEYBOARD_MIN_HEIGHT_DP = 180
        private const val KEYBOARD_MAX_HEIGHT_DP = 380
        private const val KEYBOARD_DEFAULT_HEIGHT_DP = 240
        private const val KEYBOARD_MIN_HEIGHT_LANDSCAPE_DP = 95
        private const val KEYBOARD_MAX_HEIGHT_LANDSCAPE_DP = 175
        private const val KEYBOARD_DEFAULT_HEIGHT_LANDSCAPE_DP = 115
    }

    enum class KeyboardMode {
        ZHUYIN,         // 12 鍵注音 (9 鍵)
        ZHUYIN_FULL,    // 41 鍵大千全注音
        NUMBER_SYM,     // 12 鍵數字/符號
        ENGLISH_QWERTY, // 26 鍵英文全鍵盤
        HANDWRITING     // 手寫輸入
    }

    enum class EnglishCaseState {
        LOWER,          // 全小寫 (abc)
        FIRST_UPPER,    // 首字母大寫 (Abc)
        ALL_UPPER       // 全大寫鎖定 (ABC)
    }

    enum class SymbolTab {
        FULLWIDTH, HALFWIDTH, DPAD, MATH, CLIPBOARD, EMOJI, KAOMOJI, SNIPPET
    }

    enum class HapticType {
        KEY_PRESS,      // 普通點按
        COMMIT,         // 確認上屏 (雙脈衝)
        DELETE,         // 刪除退格
        MODE_SWITCH,    // 鍵盤模式切換
        REPEAT_DELETE   // 連續長按刪除
    }

    private var currentMode = KeyboardMode.ZHUYIN
    private var lastChineseMode = KeyboardMode.ZHUYIN
    private var isSimplified = false
    private var englishCaseState = EnglishCaseState.LOWER
    private val isCapsLock: Boolean
        get() = englishCaseState != EnglishCaseState.LOWER
    private lateinit var symbolPanelController: SymbolPanelController
    private val currentSymbolTab: SymbolTab
        get() = if (::symbolPanelController.isInitialized) symbolPanelController.currentSymbolTab else SymbolTab.DPAD
    private var lastCommittedWord: String? = null
    /** 最近一次上屏的時間；超過 [ZhuyinT9Engine.CONTEXT_MAX_GAP_MS] 就不當成同一句話的上下文 */
    private var lastCommitUptime = 0L
    /** 刪掉剛上屏的詞時，同一個詞其餘字的退格不能再回滾更早的學習 */
    private var ignoreRevokeBackspaces = 0

    private fun freshContextWord(): String? =
        if (lastCommittedWord != null && SystemClock.uptimeMillis() - lastCommitUptime <= ZhuyinT9Engine.CONTEXT_MAX_GAP_MS) lastCommittedWord else null
    private val fullZhuyinBuffer = StringBuilder()

    private lateinit var engine: ZhuyinT9Engine
    private var candidateScroll: HorizontalScrollView? = null
    private var candidateMoreIndicator: TextView? = null
    private var btnCandidateExpand: Button? = null
    private var layoutCandidateGrid: LinearLayout? = null
    private var btnCandidateGridClose: Button? = null
    private var scrollCandidateGrid: ScrollView? = null
    private var containerCandidateGrid: LinearLayout? = null
    private var tvCandidateGridTitle: TextView? = null
    private var isCandidateGridOpen = false
    /** 展開候選前的主鍵盤高度（px，Int.MIN_VALUE 表示沒有展開中）；收合時還原。 */
    private var gridSavedMainHeightPx = Int.MIN_VALUE
    private var currentCandidateList: List<DictEntry> = emptyList()

    private lateinit var candidateContainer: LinearLayout
    private lateinit var layoutSymbols: LinearLayout
    private lateinit var scrollZhuyinCombos: ScrollView
    private lateinit var containerZhuyinCombos: LinearLayout
    private val candidateTextViewPool = ArrayList<TextView>()
    private val comboButtonPool = ArrayList<Button>()

    // 底線候選文字同音字/同拼法逐字替換狀態 (1.6.5)
    private var isHomophoneSelectionMode = false
    private var homophoneCharIndex: Int = -1
    private var customComposingWord: String? = null
    private val replacedCharsMap = mutableMapOf<Int, Pair<String, String>>() // index -> Pair(newChar, zhuyin)
    private var lastComposingStart: Int = -1
    private var lastComposingEnd: Int = -1

    // 英文鍵盤頂部數字鍵快速雙擊出符號之狀態偵測
    private var lastNumberKeyTapTime: Long = 0L
    private var lastTappedNumberKey: String? = null

    // 新酷音 / PIME 標準組句與光標編輯模式
    private val composingSentence = StringBuilder()
    private val composingSyllables = mutableListOf<String>() // 已結算的音節序列 (如 ["ㄓ", "ㄉㄠˋ"])
    private val pinnedSentenceChars = mutableMapOf<Int, String>() // 游標選字鎖定 (index -> char)
    private var sentenceCursor = 0
    private var isSentenceSelecting = false
    private var physicalCandidatePageIndex = 0 // 實體鍵盤 48dp 迷你候選列當前頁碼
    private var physicalCandidatePages: List<List<DictEntry>> = emptyList() // 依當前螢幕方向與可用寬度動態切分之候選字分頁
    private var isSymbolLeadMode = false // 新注音前導鍵 (`) 快速標點符號模式
    private val ZHUYIN_INITIALS = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙ"
    private val ZHUYIN_FINALS = "ㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ"
    private val ZHUYIN_TONES = "ˇˋˊ˙"

    private lateinit var layout12Key: LinearLayout
    private lateinit var layoutQwerty: LinearLayout
    private lateinit var layoutHandwriting: FrameLayout
    private lateinit var layoutZhuyinFull: LinearLayout
    private lateinit var layoutSymbolPanel: LinearLayout
    private lateinit var layoutMainFrame: FrameLayout
    private lateinit var layoutResizeHandle: FrameLayout
    private lateinit var layoutBottomBar: LinearLayout
    private lateinit var layoutCandidateBar: LinearLayout
    private lateinit var layoutFloatingDragBar: View
    private lateinit var floatingDragHandle: View
    private lateinit var btnFloatingResizeLeft: View
    private lateinit var btnFloatingResizeRight: View
    private lateinit var btnFloatingDock: Button
    private lateinit var layoutFloatingDockedHandle: View
    private var isFloatingDocked = false
    private var floatingWidthDp: Int = 330
    private var floatingHeightDp: Int = 115
    private var floatingOffsetX: Float = 0f
    private var floatingOffsetY: Float = 0f
    private var isHardwareKeyboardConnected = false
    private lateinit var handwritingCanvas: com.bopomofo.t9ime.ui.HandwritingCanvasView
    private var googleRecognizer: com.bopomofo.t9ime.engine.GoogleHandwritingRecognizer? = null

    private fun ensureHandwritingRecognizer(): com.bopomofo.t9ime.engine.GoogleHandwritingRecognizer {
        val existing = googleRecognizer
        if (existing != null) return existing
        return synchronized(this) {
            googleRecognizer ?: com.bopomofo.t9ime.engine.GoogleHandwritingRecognizer(this).apply {
                setup(
                    languageTag = "zh-Hant",
                    onModelReady = {
                        android.util.Log.d("BopomofoIME", "Google ML Kit Digital Ink model ready")
                    },
                    onDownloading = {
                        android.util.Log.d("BopomofoIME", "Google ML Kit Digital Ink model downloading...")
                    }
                )
            }.also { googleRecognizer = it }
        }
    }

    private var rootView: View? = null
    private var vibrator: Vibrator? = null
    private var cachedVibrationEnabled = true
    private var cachedVibrationStrength = 5
    private var lastAppliedTheme: com.bopomofo.t9ime.theme.AppTheme? = null
    private var lastAppliedNightMode: Int? = null
    private var lastHapticTime = 0L
    private val hapticExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue(1),
        java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()
    )

    private lateinit var btnMode123: Button
    private lateinit var btnLangToggle: Button
    private lateinit var btnFullEnter: Button
    private lateinit var btnFullBackspace: Button
    private lateinit var btnFullEr: com.bopomofo.t9ime.ui.ZhuyinFullCompassKey
    private lateinit var btnSpaceSwipe: SwipeKeyButton
    private lateinit var btnQwertyToggle: SwipeKeyButton
    private lateinit var spacerBottomBar: View
    private lateinit var btnSymbolDrawer: Button
    private lateinit var containerSymbolContent: FrameLayout
    private var layoutZhuyinPreview: LinearLayout? = null
    private var tvZhuyinFullPreview: TextView? = null
    private var voiceInputController: com.bopomofo.t9ime.voice.VoiceInputController? = null
    private var layoutVoiceIndicator: View? = null
    private var tvVoiceText: TextView? = null
    private var btnVoiceStop: Button? = null
    private var btnVoiceCancel: Button? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val repeatHandler = Handler(Looper.getMainLooper())
    private var isRepeatingBackspace = false
    private val INITIAL_REPEAT_DELAY = 400L
    private val REPEAT_INTERVAL = 60L

    private val backspaceRunnable = object : Runnable {
        override fun run() {
            if (isRepeatingBackspace) {
                performBackspace()
                repeatHandler.postDelayed(this, REPEAT_INTERVAL)
            }
        }
    }

    private var lastUserTypingTime: Long = 0L
    private var activeHomophonePopup: android.widget.PopupMenu? = null
    private var layoutCustomWordBuilder: LinearLayout? = null
    private var btnWordBuilderConfirm: Button? = null
    private var btnWordBuilderCancel: Button? = null
    private var containerWordBuilderChars: LinearLayout? = null
    private var tvWordBuilderHint: TextView? = null
    private var containerWordBuilderHomophones: LinearLayout? = null
    private var isCustomWordBuilderOpen: Boolean = false
    private var editingCustomWordEntry: DictEntry? = null
    private val editingCustomWordChars = mutableListOf<String>()
    private val editingCustomWordSyllables = mutableListOf<String>()
    private var editingSelectedCharIndex: Int = 0
    private var btnToneAll: Button? = null
    private var btnTone1: Button? = null
    private var btnTone2: Button? = null
    private var btnTone3: Button? = null
    private var btnTone4: Button? = null
    private var btnTone5: Button? = null
    private var editingCurrentToneFilter: Char? = null
    private var clipListener: android.content.ClipboardManager.OnPrimaryClipChangedListener? = null

    /**
     * 檢測是否應停用行內底線組字 (setComposingText) 改走外置候選列組字模式 (方案 1)
     * 解決 Termux、遊戲、或特殊自訂輸入框 (TYPE_NULL) 無 Composing 支援導致的注音重複疊加 bug
     */
    fun shouldBypassInlineComposing(): Boolean {
        if (!PreferencesRepository.isInlineComposingEnabled(this)) {
            return true
        }
        val editorInfo = currentInputEditorInfo ?: return false
        val inputType = editorInfo.inputType

        if (inputType == android.text.InputType.TYPE_NULL ||
            (inputType and android.text.InputType.TYPE_MASK_CLASS) == android.text.InputType.TYPE_NULL) {
            return true
        }
        val pkg = editorInfo.packageName?.lowercase() ?: ""
        if (pkg.contains("com.termux") ||
            pkg.contains("terminal") ||
            pkg.contains("connectbot") ||
            pkg.contains("org.connectbot") ||
            pkg.contains("jackpal.androidterm")) {
            return true
        }
        return false
    }


    fun isCurrentInputPassword(): Boolean {
        val editorInfo = currentInputEditorInfo ?: return false
        val inputType = editorInfo.inputType
        val variation = inputType and android.text.InputType.TYPE_MASK_VARIATION
        return variation == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                ((inputType and android.text.InputType.TYPE_MASK_CLASS) == android.text.InputType.TYPE_CLASS_NUMBER &&
                        variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    }

    private fun dismissHomophonePopup() {
        try {
            activeHomophonePopup?.dismiss()
        } catch (_: Exception) {}
        activeHomophonePopup = null
    }

    override fun onCreate() {
        val t0 = android.os.SystemClock.elapsedRealtime()
        android.util.Log.d("BopomofoIME_Perf", "[Perf] Service.onCreate 開始")
        super.onCreate()
        com.bopomofo.t9ime.util.CrashLogger.install(this)
        try {
            engine = ZhuyinT9Engine(this).apply {
                onDictionaryLoadedListener = {
                    if (hasComposing()) {
                        refreshUI(getCandidates())
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("BopomofoIME", "Engine 初始化例外", e)
        }
        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vibratorManager?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

        // 剪貼簿歷史與常用短語初始化
        ClipboardHistoryManager.init(this)
        SnippetManager.init(this)

        try {
            val clipManager = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            val listener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
                ClipboardHistoryManager.syncFromSystemAsync(this, isCurrentInputPassword())
            }
            clipListener = listener
            clipManager?.addPrimaryClipChangedListener(listener)
        } catch (_: Exception) {}

        // 註冊硬體輸入設備即時拔插監聽器（精準感知 USB / 藍牙鍵盤拔除與接入）
        try {
            val im = getSystemService(Context.INPUT_SERVICE) as? InputManager
            im?.registerInputDeviceListener(inputDeviceListener, null)
        } catch (_: Exception) {}

        // 註冊偏好設定即時監聽（全鍵盤風格、標點顯示變動時立即可見）
        try {
            getSharedPreferences("ime_prefs", Context.MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(prefsChangeListener)
        } catch (_: Exception) {}

        val totalElapsed = android.os.SystemClock.elapsedRealtime() - t0
        android.util.Log.d("BopomofoIME_Perf", "[Perf] Service.onCreate 完成，總耗時: ${totalElapsed}ms")
    }

    private val prefsChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == PreferencesRepository.KEY_FULL_KEYBOARD_LAYOUT_STYLE ||
            key == PreferencesRepository.KEY_SHOW_BOTTOM_PUNCTUATION) {
            mainHandler.post {
                checkAndApplyFullKeyboardLayout(force = true)
                updateKeyboardModeUI()
            }
        }
    }

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            val hasKeyboard = isPhysicalKeyboardPresent()
            isHardwareKeyboardConnected = hasKeyboard
            updateHardwareKeyboardState()
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            // 外接鍵盤拔掉瞬間立刻重設狀態並恢復虛擬鍵盤！
            val hasKeyboard = isPhysicalKeyboardPresent()
            isHardwareKeyboardConnected = hasKeyboard
            updateHardwareKeyboardState()
        }

        override fun onInputDeviceChanged(deviceId: Int) {
            val hasKeyboard = isPhysicalKeyboardPresent()
            isHardwareKeyboardConnected = hasKeyboard
            updateHardwareKeyboardState()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            getSharedPreferences("ime_prefs", Context.MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(prefsChangeListener)
        } catch (_: Exception) {}
        try {
            voiceInputController?.unregister()
        } catch (_: Exception) {}
        voiceInputController = null
        repeatHandler.removeCallbacksAndMessages(null)
        try {
            val im = getSystemService(Context.INPUT_SERVICE) as? InputManager
            im?.unregisterInputDeviceListener(inputDeviceListener)
        } catch (_: Exception) {}
        try {
            clipListener?.let { listener ->
                val clipManager = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                clipManager?.removePrimaryClipChangedListener(listener)
            }
        } catch (_: Exception) {}
        clipListener = null
        try {
            googleRecognizer?.close()
        } catch (_: Exception) {}
        if (::engine.isInitialized) {
            try {
                engine.close()
            } catch (_: Exception) {}
        }
        try {
            hapticExecutor.shutdownNow()
        } catch (_: Exception) {}
    }

    override fun onEvaluateFullscreenMode(): Boolean {
        // 嚴格禁用全螢幕覆蓋模式（Extract Mode），確保橫向或多重視窗下原 App 背景完全可見，絕不霸佔全畫面
        return false
    }

    override fun onConfigureWindow(win: android.view.Window, isFullscreen: Boolean, isCandidatesOnly: Boolean) {
        super.onConfigureWindow(win, isFullscreen, isCandidatesOnly)
        // 確保 IME Window 本體完全透明且不繪製背景色，杜絕橫向懸浮模式下系統 Window 預設白色背景覆蓋
        win.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        win.setDimAmount(0f)
        win.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        win.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        win.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            win.isNavigationBarContrastEnforced = false
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            try {
                win.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
                ) {
                    handleBackPressed()
                }
            } catch (_: Exception) {}
        }
        val isLandscape = isPhoneLandscapeMode()
        val is9KeyMode = currentMode == KeyboardMode.ZHUYIN || currentMode == KeyboardMode.NUMBER_SYM
        if (isLandscape && is9KeyMode) {
            // 橫向 9 鍵懸浮模式：視窗擴展為全螢幕，突破 WRAP_CONTENT 裁切限制，可自由拉到螢幕頂端
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            win.setGravity(Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
        } else {
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.setGravity(Gravity.BOTTOM)
        }
    }

    override fun updateFullscreenMode() {
        super.updateFullscreenMode()
        // 同步關閉 ExtractView，防止 Android 系統自動插入全螢幕編輯框
        setExtractViewShown(false)
    }

    override fun onEvaluateInputViewShown(): Boolean {
        // 無論是否連接外接實體鍵盤，一律顯示 InputView 以呈現候選字列（相容實體鍵盤 48dp 迷你候選條）
        return true
    }

    /**
     * 判定當前是否處於「手機手持狹窄橫向模式」（非平板、非外接大螢幕桌面模式）
     * 條件：橫向 (LANDSCAPE) 且 螢幕垂直高度 < 500dp
     */
    private fun isPhoneLandscapeMode(): Boolean {
        val conf = resources.configuration
        return conf.orientation == Configuration.ORIENTATION_LANDSCAPE && conf.screenHeightDp < 500
    }

    /**
     * 依當前顯示情境（手機直向、手機橫向、外接桌面/大螢幕）套用最適鍵盤高度與緊湊版面
     */
    private fun applyAdaptiveKeyboardHeight() {
        if (!::layoutMainFrame.isInitialized || !::layoutCandidateBar.isInitialized || !::layoutBottomBar.isInitialized || !::layoutResizeHandle.isInitialized) return
        val density = resources.displayMetrics.density
        val isLandscape = isPhoneLandscapeMode()
        val isFullKeyboard = currentMode == KeyboardMode.ZHUYIN_FULL || currentMode == KeyboardMode.ENGLISH_QWERTY

        if (isLandscape) {
            val savedLandscapeDp = PreferencesRepository.getKeyboardHeightLandscapeDp(this)
            // 全鍵盤 4 列必須有足夠高度（至少 150dp，每列約 37dp）杜絕注音符號上下被裁切；9 鍵懸浮小鍵盤則依使用者自由縮放高度（預設 115dp）
            val defaultDp = if (isFullKeyboard) savedLandscapeDp.coerceAtLeast(155) else PreferencesRepository.getFloatingHeightDp(this)
            val minDp = if (isFullKeyboard) 140 else 80
            val maxDp = if (isFullKeyboard) 200 else 240
            val minHeightPx = (minDp * density).toInt()
            val maxHeightPx = (maxDp * density).toInt()
            val heightPx = (defaultDp * density).toInt().coerceIn(minHeightPx, maxHeightPx)
            layoutMainFrame.layoutParams.height = heightPx
            layoutCandidateBar.layoutParams.height = (36 * density).toInt()
            layoutBottomBar.layoutParams.height = (34 * density).toInt()
            layoutResizeHandle.layoutParams.height = (6 * density).toInt()
        } else {
            val savedDp = PreferencesRepository.getKeyboardHeightDp(this)
            val minHeightPx = (KEYBOARD_MIN_HEIGHT_DP * density).toInt()
            val maxHeightPx = (KEYBOARD_MAX_HEIGHT_DP * density).toInt()
            val heightPx = (savedDp * density).toInt().coerceIn(minHeightPx, maxHeightPx)
            layoutMainFrame.layoutParams.height = heightPx
            layoutCandidateBar.layoutParams.height = (48 * density).toInt()
            layoutBottomBar.layoutParams.height = (48 * density).toInt()
            layoutResizeHandle.layoutParams.height = (16 * density).toInt()
        }
        layoutMainFrame.requestLayout()
        layoutCandidateBar.requestLayout()
        layoutBottomBar.requestLayout()
        layoutResizeHandle.requestLayout()
    }

    /**
     * 計算橫向 9 鍵懸浮小鍵盤可見實體（候選字列 + 主鍵盤 + 底部列 + 拖曳把手 + padding）的實際像素高度
     */
    private fun getFloatingContentHeightPx(density: Float): Int {
        val candH = if (::layoutCandidateBar.isInitialized && layoutCandidateBar.visibility == View.VISIBLE) {
            layoutCandidateBar.height.takeIf { it > 0 } ?: (36 * density).toInt()
        } else 0
        val mainH = if (::layoutMainFrame.isInitialized && layoutMainFrame.visibility == View.VISIBLE) {
            layoutMainFrame.height.takeIf { it > 0 } ?: (floatingHeightDp * density).toInt()
        } else 0
        val bottomH = if (::layoutBottomBar.isInitialized && layoutBottomBar.visibility == View.VISIBLE) {
            layoutBottomBar.height.takeIf { it > 0 } ?: (34 * density).toInt()
        } else 0
        val dragH = if (::layoutFloatingDragBar.isInitialized && layoutFloatingDragBar.visibility == View.VISIBLE) {
            layoutFloatingDragBar.height.takeIf { it > 0 } ?: (22 * density).toInt()
        } else 0
        val paddingV = (4 * density).toInt() // 上下 padding 總和 (各 2dp)
        return candH + mainH + bottomH + dragH + paddingV
    }

    override fun onComputeInsets(outInsets: InputMethodService.Insets) {
        super.onComputeInsets(outInsets)
        val root = rootView ?: return
        val isLandscape = isPhoneLandscapeMode()
        val is9KeyMode = currentMode == KeyboardMode.ZHUYIN || currentMode == KeyboardMode.NUMBER_SYM

        if (isLandscape && is9KeyMode) {
            val screenHeight = resources.displayMetrics.heightPixels

            // 核心痛點解決：不佔用原本輸入區塊、絕不把底層 App 內容頂上去或留下大白底！
            // 將 contentTopInsets 與 visibleTopInsets 設為螢幕真實全高度（告知系統此懸浮鍵盤佔用高度為 0，絕不觸發底層 adjustResize）
            outInsets.contentTopInsets = screenHeight
            outInsets.visibleTopInsets = screenHeight
            outInsets.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_REGION

            if (isFloatingDocked) {
                // 收進邊緣時，僅邊緣迷你把手區域接收觸控點擊
                if (::layoutFloatingDockedHandle.isInitialized && layoutFloatingDockedHandle.visibility == View.VISIBLE) {
                    val handleLoc = IntArray(2)
                    layoutFloatingDockedHandle.getLocationInWindow(handleLoc)
                    val hLeft = handleLoc[0]
                    val hTop = handleLoc[1]
                    val hRight = hLeft + layoutFloatingDockedHandle.width
                    val hBottom = hTop + layoutFloatingDockedHandle.height
                    outInsets.touchableRegion.set(hLeft, hTop, hRight, hBottom)
                } else {
                    outInsets.touchableRegion.setEmpty()
                }
            } else {
                // 懸浮視窗本體觸控感應區：以視圖在 Window 內的真實絕對座標（getLocationInWindow）計算，其餘螢幕 100% 穿透
                if (::layoutCandidateBar.isInitialized && ::layoutFloatingDragBar.isInitialized) {
                    val candLoc = IntArray(2)
                    val dragLoc = IntArray(2)
                    layoutCandidateBar.getLocationInWindow(candLoc)
                    layoutFloatingDragBar.getLocationInWindow(dragLoc)
                    val left = candLoc[0]
                    val top = candLoc[1]
                    val right = candLoc[0] + layoutCandidateBar.width
                    val bottom = dragLoc[1] + layoutFloatingDragBar.height
                    outInsets.touchableRegion.set(left, top, right, bottom)
                } else {
                    val density = resources.displayMetrics.density
                    val kbContentHeight = getFloatingContentHeightPx(density)
                    val left = (root.paddingLeft + root.translationX).toInt().coerceAtLeast(0)
                    val right = (root.width - root.paddingRight + root.translationX).toInt().coerceAtMost(root.width)
                    val top = (screenHeight - kbContentHeight + root.translationY).toInt().coerceAtLeast(0)
                    val bottom = (screenHeight + root.translationY).toInt().coerceAtMost(screenHeight)
                    outInsets.touchableRegion.set(left, top, right, bottom)
                }
            }
        }
    }

    override fun onStartInput(attribute: android.view.inputmethod.EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        if (!restarting) {
            val hasActiveComposing = (::engine.isInitialized && engine.hasComposing()) ||
                    fullZhuyinBuffer.isNotEmpty() ||
                    composingSentence.isNotEmpty()
            if (hasActiveComposing) {
                currentInputConnection?.finishComposingText()
            }
            if (::engine.isInitialized) {
                engine.clear()
            }
            fullZhuyinBuffer.clear()
            composingSentence.clear()
            composingSyllables.clear()
            pinnedSentenceChars.clear()
            sentenceCursor = 0
            isSentenceSelecting = false
            customComposingWord = null
            isHomophoneSelectionMode = false
            homophoneCharIndex = -1
            lastComposingStart = -1
            lastComposingEnd = -1
            // 換輸入框：上一個欄位的詞不是這裡的上下文，也不能再回滾
            if (::engine.isInitialized) engine.learnBarrier()
            ignoreRevokeBackspaces = 0
            lastCommittedWord = null
        }
    }

    override fun onStartInputView(info: android.view.inputmethod.EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        // 每次彈出鍵盤時，若有未結算組字才重設，絕不干擾目標 App 的游標與長按選單
        if (engine.hasComposing() || fullZhuyinBuffer.isNotEmpty()) {
            currentInputConnection?.finishComposingText()
            engine.clear()
            fullZhuyinBuffer.clear()
        }
        // 快取震動設定，避免按鍵高頻輸入時讀取 SharedPreferences
        cachedVibrationEnabled = PreferencesRepository.isVibrationEnabled(this)
        cachedVibrationStrength = PreferencesRepository.getVibrationStrength(this).coerceIn(5, 100)
        // 每次彈出輸入法，即時檢測實體鍵盤是否依然在線，若已拔除則立即恢復虛擬鍵盤
        val hasPhysical = isPhysicalKeyboardPresent()
        isHardwareKeyboardConnected = hasPhysical

        rootView?.let { root ->
            // 快取檢測：僅在主題或系統深色模式變動時才遍歷整棵 View 樹，避免每次彈出鍵盤重複重繪
            val currentTheme = ThemeManager.getCurrentTheme(this)
            val currentNightMode = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
            if (lastAppliedTheme != currentTheme || lastAppliedNightMode != currentNightMode) {
                lastAppliedTheme = currentTheme
                lastAppliedNightMode = currentNightMode
                ThemeManager.applyTheme(root, currentTheme)
            }
            applyAdaptiveKeyboardHeight()
            applyFloatingLayout()
            checkAndApplyFullKeyboardLayout()
            updateKeyboardModeUI()
            updateHardwareKeyboardState(hasPhysical)
        }
        if (!isCurrentInputPassword()) {
            ClipboardHistoryManager.syncFromSystemAsync(this, false)
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val hasPhysical = isPhysicalKeyboardPresent()
        if (!hasPhysical) {
            isHardwareKeyboardConnected = false
        }
        rootView?.let { root ->
            val currentTheme = ThemeManager.getCurrentTheme(this)
            val currentNightMode = newConfig.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
            lastAppliedTheme = currentTheme
            lastAppliedNightMode = currentNightMode
            ThemeManager.applyTheme(root, currentTheme)
            applyAdaptiveKeyboardHeight()
            if (::layoutZhuyinFull.isInitialized) {
                setupZhuyinFullLayout(root)
            }
            if (::layoutQwerty.isInitialized) {
                setupQwertyLayout(root)
            }
            applyFloatingLayout()
            updateKeyboardModeUI()
            updateHardwareKeyboardState(hasPhysical)
            if (isHardwareKeyboardConnected && currentCandidateList.isNotEmpty()) {
                physicalCandidatePageIndex = 0
                updateCandidateBar(currentCandidateList)
            }
        }
    }

    /**
     * 動態真實檢測系統中是否存在非虛擬的實體字母鍵盤（USB 或藍牙外接鍵盤）
     */
    private fun isPhysicalKeyboardPresent(): Boolean {
        try {
            val im = getSystemService(Context.INPUT_SERVICE) as? InputManager ?: return false
            for (id in im.inputDeviceIds) {
                val dev = im.getInputDevice(id) ?: continue
                if (dev.isVirtual) continue
                val sources = dev.sources
                val isKeyboard = (sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
                if (isKeyboard && dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
                    return true
                }
            }
        } catch (_: Exception) {}
        return false
    }

    private fun updateHardwareKeyboardState(hasPhysical: Boolean = isPhysicalKeyboardPresent()) {
        if (!::layoutMainFrame.isInitialized || !::layoutBottomBar.isInitialized || !::layoutResizeHandle.isInitialized) return
        // 核心關鍵：若實體鍵盤已經被拔掉，hardConnected 絕對為 false，虛擬鍵盤無條件完全長回來！
        val hardConnected = isHardwareKeyboardConnected && hasPhysical
        isHardwareKeyboardConnected = hardConnected

        if (hardConnected) {
            // 實體鍵盤接入中：折疊大面積虛擬鍵盤與工具列，保留 48dp 迷你候選列
            layoutMainFrame.visibility = View.GONE
            layoutBottomBar.visibility = View.GONE
            layoutResizeHandle.visibility = View.GONE
        } else {
            // 實體鍵盤已拔掉：虛擬鍵盤面板完全恢復！
            layoutMainFrame.visibility = View.VISIBLE
            layoutBottomBar.visibility = View.VISIBLE
            layoutResizeHandle.visibility = View.VISIBLE
            updateKeyboardModeUI()
            updateCandidateBar(currentCandidateList)
        }
    }

    /**
     * 觸發多級細緻按鍵震動反饋（依據輸入法設定的開關與強度，細分普通按鍵、確認上屏、退格刪除、模式切換等波形）
     */
    /**
     * 旗艦級微動觸感引擎：
     * 1. 0ms 主線程零延遲：全面透過背景非同步執行緒 (hapticExecutor) 派發 Vibrator，徹底消滅 Binder IPC 阻塞！
     * 2. 精準映射強度與時長：嚴格根據 cachedVibrationStrength (5~100) 調節 durationMs 與 amplitude，
     *    支援 Android 8.0+ createOneShot，兼顧線性馬達與轉子馬達，杜絕假成功啞火！
     * 3. 雙指快打防發麻節流 (Anti-Fatigue Throttle)：兩鍵敲擊小於 25ms 時自動節流，防止馬達物理連續起振發麻黏滯。
     */
    private fun triggerHapticFeedback(type: HapticType = HapticType.KEY_PRESS) {
        if (isHardwareKeyboardConnected) {
            isHardwareKeyboardConnected = false
            updateHardwareKeyboardState()
        }
        try {
            if (!cachedVibrationEnabled) return

            val now = SystemClock.uptimeMillis()
            // 快打防發麻保護：極速敲擊間隔小於 25ms 時節流，避免馬達物理重疊發麻
            if (type == HapticType.KEY_PRESS && now - lastHapticTime < 25L) {
                return
            }
            lastHapticTime = now

            val vib = vibrator
            if (vib != null && vib.hasVibrator() && !hapticExecutor.isShutdown) {
                val strength = cachedVibrationStrength.coerceIn(5, 100)
                try {
                    hapticExecutor.execute {
                    try {
                        val durationMs = when (type) {
                            HapticType.KEY_PRESS -> ((strength * 0.45f) + 6f).toLong().coerceIn(8L, 50L)
                            HapticType.COMMIT -> ((strength * 0.65f) + 10f).toLong().coerceIn(12L, 75L)
                            HapticType.DELETE, HapticType.REPEAT_DELETE -> ((strength * 0.4f) + 5f).toLong().coerceIn(6L, 45L)
                            HapticType.MODE_SWITCH -> ((strength * 0.8f) + 12f).toLong().coerceIn(15L, 90L)
                        }
                        val amplitude = when (type) {
                            HapticType.KEY_PRESS -> ((strength / 100f) * 190 + 65).toInt().coerceIn(1, 255)
                            HapticType.COMMIT -> ((strength / 100f) * 200 + 55).toInt().coerceIn(1, 255)
                            HapticType.DELETE, HapticType.REPEAT_DELETE -> ((strength / 100f) * 180 + 60).toInt().coerceIn(1, 255)
                            HapticType.MODE_SWITCH -> ((strength / 100f) * 210 + 45).toInt().coerceIn(1, 255)
                        }

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            val effect = VibrationEffect.createOneShot(durationMs, amplitude)
                            vib.vibrate(effect)
                        } else {
                            @Suppress("DEPRECATION")
                            vib.vibrate(durationMs)
                        }
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            // 忽略非致命震動異常
        }
    }

    override fun onCreateInputView(): View {
        val tViewStart = android.os.SystemClock.elapsedRealtime()
        android.util.Log.d("BopomofoIME_Perf", "[Perf] onCreateInputView 開始")

        candidateTextViewPool.clear()
        comboButtonPool.clear()

        val tInflateStart = android.os.SystemClock.elapsedRealtime()
        val root = layoutInflater.inflate(R.layout.keyboard_view, null)
        val inflateElapsed = android.os.SystemClock.elapsedRealtime() - tInflateStart
        android.util.Log.d("BopomofoIME_Perf", "[Perf] keyboard_view.xml Inflate 耗時: ${inflateElapsed}ms")

        rootView = root
        candidateScroll = root.findViewById(R.id.candidate_scroll)
        candidateContainer = root.findViewById(R.id.candidate_container)
        candidateMoreIndicator = root.findViewById(R.id.candidate_more_indicator)
        candidateMoreIndicator?.setOnClickListener {
            triggerHapticFeedback()
            candidateScroll?.smoothScrollBy(320, 0)
        }
        candidateScroll?.setOnScrollChangeListener { _, scrollX, _, _, _ ->
            val maxScroll = (candidateContainer.width - (candidateScroll?.width ?: 0)).coerceAtLeast(0)
            if (scrollX >= maxScroll - 16) {
                candidateMoreIndicator?.visibility = View.GONE
            } else if (candidateContainer.width > (candidateScroll?.width ?: 0)) {
                candidateMoreIndicator?.visibility = View.VISIBLE
            }
        }
        candidateScroll?.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                if (isHardwareKeyboardConnected && !isPhysicalKeyboardPresent()) {
                    isHardwareKeyboardConnected = false
                    updateHardwareKeyboardState()
                }
            }
            false
        }
        layoutSymbols = root.findViewById(R.id.layout_symbols)
        scrollZhuyinCombos = root.findViewById(R.id.scroll_zhuyin_combos)
        containerZhuyinCombos = root.findViewById(R.id.container_zhuyin_combos)

        layout12Key = root.findViewById(R.id.layout_12key)
        layoutQwerty = root.findViewById(R.id.layout_qwerty)
        layoutHandwriting = root.findViewById(R.id.layout_handwriting)
        layoutMainFrame = root.findViewById(R.id.layout_main_frame)
        layoutResizeHandle = root.findViewById(R.id.layout_resize_handle)
        layoutBottomBar = root.findViewById(R.id.layout_bottom_bar)
        layoutCandidateBar = root.findViewById(R.id.layout_candidate_bar)
        layoutZhuyinPreview = root.findViewById(R.id.layout_zhuyin_preview)
        tvZhuyinFullPreview = root.findViewById(R.id.tv_zhuyin_full_preview)
        tvZhuyinFullPreview?.typeface = FontCache.getBopomofoBoldTypeface(this)
        tvZhuyinFullPreview?.setOnClickListener {
            triggerHapticFeedback(HapticType.COMMIT)
            val textToCommit = tvZhuyinFullPreview?.text?.toString() ?: ""
            if (textToCommit.isNotEmpty()) {
                val rawZhuyin = textToCommit.replace(" ", "")
                safeCommitText(rawZhuyin)
                clearCandidateBar()
                engine.clear()
                fullZhuyinBuffer.clear()
                composingSentence.clear()
                composingSyllables.clear()
                pinnedSentenceChars.clear()
                sentenceCursor = 0
                isSentenceSelecting = false
                currentInputConnection?.finishComposingText()
                updateZhuyinFullPreview()
            }
        }
        handwritingCanvas = root.findViewById(R.id.handwriting_canvas)

        // 依當前直向/橫向動態套用鍵盤高度（手機橫向自適應緊湊預設 145dp，直向 240dp）
        applyAdaptiveKeyboardHeight()

        var startY = 0f
        var startHeight = 0
        layoutResizeHandle.setOnTouchListener { _, event ->
            val density = resources.displayMetrics.density
            val isLandscape = isPhoneLandscapeMode()
            val minHeightPx = if (isLandscape) (KEYBOARD_MIN_HEIGHT_LANDSCAPE_DP * density).toInt() else (KEYBOARD_MIN_HEIGHT_DP * density).toInt()
            val maxHeightPx = if (isLandscape) (KEYBOARD_MAX_HEIGHT_LANDSCAPE_DP * density).toInt() else (KEYBOARD_MAX_HEIGHT_DP * density).toInt()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = event.rawY
                    startHeight = layoutMainFrame.height
                    triggerHapticFeedback()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaY = startY - event.rawY // 向上拉 deltaY > 0 -> 高度放大
                    val newHeight = (startHeight + deltaY).toInt().coerceIn(minHeightPx, maxHeightPx)
                    if (layoutMainFrame.height != newHeight) {
                        layoutMainFrame.layoutParams.height = newHeight
                        layoutMainFrame.requestLayout()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val finalDp = (layoutMainFrame.height / density).toInt()
                    if (isLandscape) {
                        PreferencesRepository.setKeyboardHeightLandscapeDp(this, finalDp)
                    } else {
                        PreferencesRepository.setKeyboardHeightDp(this, finalDp)
                    }
                    triggerHapticFeedback()
                    true
                }
                else -> false
            }
        }

        handwritingCanvas.onRecognizeListener = { strokes ->
            val recognizer = ensureHandwritingRecognizer()
            if (recognizer.isReady()) {
                recognizer.recognize(
                    strokes,
                    onSuccess = { texts ->
                        if (isInputViewShown && currentMode == KeyboardMode.HANDWRITING) {
                            val candidates = texts.map { DictEntry(it, "", 100000) }
                            if (candidates.isNotEmpty()) {
                                updateCandidateBar(candidates)
                            }
                        }
                    },
                    onError = {
                        android.util.Log.e("BopomofoIME", "Google handwriting recognition error", it)
                    }
                )
            } else {
                val tip = if (recognizer.isDownloadingModel()) {
                    listOf(DictEntry("【手寫模型下載中，請稍候...】", "", 999999))
                } else {
                    listOf(DictEntry("【正在載入 Google 手寫模型...】", "", 999999))
                }
                updateCandidateBar(tip)
            }
        }

        root.findViewById<Button>(R.id.btn_handwriting_clear)?.setOnClickListener {
            triggerHapticFeedback()
            handwritingCanvas.clearCanvas()
            clearCandidateBar()
        }

        btnMode123 = root.findViewById(R.id.btn_mode_123)
        btnLangToggle = root.findViewById(R.id.btn_lang_toggle)
        btnFullEnter = root.findViewById(R.id.btn_full_enter)
        btnFullEnter.setOnClickListener {
            triggerHapticFeedback()
            performEnterAction()
        }
        btnFullEnter.setOnLongClickListener {
            triggerHapticFeedback(HapticType.MODE_SWITCH)
            performSearchAction()
            true
        }
        btnFullBackspace = root.findViewById(R.id.btn_full_backspace)
        btnFullBackspace.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    triggerHapticFeedback()
                    performBackspace()
                    isRepeatingBackspace = true
                    repeatHandler.postDelayed(backspaceRunnable, INITIAL_REPEAT_DELAY)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    isRepeatingBackspace = false
                    repeatHandler.removeCallbacks(backspaceRunnable)
                    true
                }
                else -> false
            }
        }
        btnFullEr = root.findViewById(R.id.btn_full_er)
        btnFullEr.primaryText = "ㄦ"
        btnFullEr.subText = "-"
        btnFullEr.leftOption = "~"
        btnFullEr.rightOption = "-"
        btnFullEr.onCommitZhuyin = { ch ->
            triggerHapticFeedback()
            handleZhuyinFullKey(ch)
        }
        btnFullEr.onCommitDirectText = { txt ->
            triggerHapticFeedback()
            commitTextDirectly(txt)
        }
        btnSpaceSwipe = root.findViewById(R.id.btn_space_swipe)
        btnQwertyToggle = root.findViewById(R.id.btn_qwerty_toggle)
        spacerBottomBar = root.findViewById(R.id.spacer_bottom_bar)
        layoutZhuyinFull = root.findViewById(R.id.layout_zhuyin_full)
        layoutSymbolPanel = root.findViewById(R.id.layout_symbol_panel)
        btnSymbolDrawer = root.findViewById(R.id.btn_symbol_drawer)
        containerSymbolContent = root.findViewById(R.id.container_symbol_content)
        layoutFloatingDragBar = root.findViewById(R.id.layout_floating_drag_bar)
        floatingDragHandle = root.findViewById(R.id.floating_drag_handle)
        btnFloatingResizeLeft = root.findViewById(R.id.btn_floating_resize_left)
        btnFloatingResizeRight = root.findViewById(R.id.btn_floating_resize_right)
        btnFloatingDock = root.findViewById(R.id.btn_floating_dock)
        layoutFloatingDockedHandle = root.findViewById(R.id.layout_floating_docked_handle)

        // 1. 懸浮視窗全螢幕任意拖曳移動
        var dragStartX = 0f
        var dragStartY = 0f
        var initialTransX = 0f
        var initialTransY = 0f
        floatingDragHandle.setOnTouchListener { _, event ->
            val density = resources.displayMetrics.density
            val screenWidthPx = resources.displayMetrics.widthPixels
            val screenHeightPx = resources.displayMetrics.heightPixels
            val isLandscape = isPhoneLandscapeMode()
            val is9KeyMode = currentMode == KeyboardMode.ZHUYIN || currentMode == KeyboardMode.NUMBER_SYM

            if (!isLandscape || !is9KeyMode) return@setOnTouchListener false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.rawX
                    dragStartY = event.rawY
                    initialTransX = root.translationX
                    initialTransY = root.translationY
                    triggerHapticFeedback()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = event.rawX - dragStartX
                    val deltaY = event.rawY - dragStartY

                    // 允許全螢幕任意移動
                    val targetWidthPx = (floatingWidthDp * density).toInt()
                    val remainingPx = (screenWidthPx - targetWidthPx).coerceAtLeast(0)
                    val baseLeft = remainingPx.toFloat()
                    val minTransX = -baseLeft
                    val maxTransX = (screenWidthPx - targetWidthPx - baseLeft).toFloat()

                    val newTransX = (initialTransX + deltaX).coerceIn(minTransX, maxTransX)
                    val kbContentHeight = getFloatingContentHeightPx(density)

                    // 動態基線校正：取得目前 View 在 Window 內的真實未位移基準頂部座標 (baseTopY)
                    val loc = IntArray(2)
                    root.getLocationInWindow(loc)
                    val baseTopY = (loc[1] - root.translationY).coerceAtLeast(0f)

                    // 向上極限：小鍵盤頂部貼齊螢幕最頂部 (y=0)
                    val minTransY = -baseTopY
                    // 向下極限：小鍵盤底部貼齊螢幕物理最底端 (y=screenHeightPx)
                    val maxTransY = (screenHeightPx - baseTopY - kbContentHeight).coerceAtLeast(minTransY)

                    val newTransY = (initialTransY + deltaY).coerceIn(minTransY, maxTransY)

                    floatingOffsetX = newTransX
                    floatingOffsetY = newTransY
                    root.translationX = newTransX
                    root.translationY = newTransY
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    PreferencesRepository.setFloatingOffsetXDp(this, (floatingOffsetX / density).toInt())
                    PreferencesRepository.setFloatingOffsetYDp(this, (floatingOffsetY / density).toInt())
                    triggerHapticFeedback()
                    true
                }
                else -> false
            }
        }

        // 2. 右下角雙向縮放錨點 (長寬分別可調、任意比例)
        var resizeStartX = 0f
        var resizeStartY = 0f
        var startWidthDp = 330
        var startHeightPx = 0
        btnFloatingResizeRight.setOnTouchListener { _, event ->
            val density = resources.displayMetrics.density
            val screenWidthPx = resources.displayMetrics.widthPixels
            val maxAllowedWidthDp = (screenWidthPx / density).toInt()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resizeStartX = event.rawX
                    resizeStartY = event.rawY
                    startWidthDp = floatingWidthDp
                    startHeightPx = layoutMainFrame.height
                    triggerHapticFeedback()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = event.rawX - resizeStartX
                    val deltaY = event.rawY - resizeStartY

                    // 寬度調整：向右拖拉變寬，向左拖拉變窄 (240dp ~ 全螢幕寬度)
                    val newWidthDp = (startWidthDp + (deltaX / density).toInt()).coerceIn(240, maxAllowedWidthDp)
                    if (newWidthDp != floatingWidthDp) {
                        floatingWidthDp = newWidthDp
                        val targetWidthPx = (floatingWidthDp * density).toInt()
                        val remainingPx = (screenWidthPx - targetWidthPx).coerceAtLeast(0)
                        val leftPad = remainingPx
                        val rightPad = 0
                        root.setPadding(leftPad, 2, rightPad, 2)
                    }

                    // 高度調整：向下拖拉高度變大，向上拖拉高度變小 (80dp ~ 240dp)
                    val newHeightPx = (startHeightPx + deltaY).toInt().coerceIn((80 * density).toInt(), (240 * density).toInt())
                    if (newHeightPx != layoutMainFrame.height) {
                        layoutMainFrame.layoutParams.height = newHeightPx
                        layoutMainFrame.requestLayout()
                        floatingHeightDp = (newHeightPx / density).toInt()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    PreferencesRepository.setFloatingWidthDp(this, floatingWidthDp)
                    PreferencesRepository.setFloatingHeightDp(this, floatingHeightDp)
                    triggerHapticFeedback()
                    true
                }
                else -> false
            }
        }

        // 3. 左下角雙向縮放錨點 (長寬分別可調、向左變寬)
        btnFloatingResizeLeft.setOnTouchListener { _, event ->
            val density = resources.displayMetrics.density
            val screenWidthPx = resources.displayMetrics.widthPixels
            val maxAllowedWidthDp = (screenWidthPx / density).toInt()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resizeStartX = event.rawX
                    resizeStartY = event.rawY
                    startWidthDp = floatingWidthDp
                    startHeightPx = layoutMainFrame.height
                    triggerHapticFeedback()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = resizeStartX - event.rawX // 向左拉變寬
                    val deltaY = event.rawY - resizeStartY

                    val newWidthDp = (startWidthDp + (deltaX / density).toInt()).coerceIn(240, maxAllowedWidthDp)
                    if (newWidthDp != floatingWidthDp) {
                        floatingWidthDp = newWidthDp
                        val targetWidthPx = (floatingWidthDp * density).toInt()
                        val remainingPx = (screenWidthPx - targetWidthPx).coerceAtLeast(0)
                        val leftPad = remainingPx
                        val rightPad = 0
                        root.setPadding(leftPad, 2, rightPad, 2)
                    }

                    val newHeightPx = (startHeightPx + deltaY).toInt().coerceIn((80 * density).toInt(), (240 * density).toInt())
                    if (newHeightPx != layoutMainFrame.height) {
                        layoutMainFrame.layoutParams.height = newHeightPx
                        layoutMainFrame.requestLayout()
                        floatingHeightDp = (newHeightPx / density).toInt()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    PreferencesRepository.setFloatingWidthDp(this, floatingWidthDp)
                    PreferencesRepository.setFloatingHeightDp(this, floatingHeightDp)
                    triggerHapticFeedback()
                    true
                }
                else -> false
            }
        }

        // 4. 收進邊緣 (Dock) 與喚出 (Undock)
        btnFloatingDock.setOnClickListener {
            triggerHapticFeedback(HapticType.MODE_SWITCH)
            PreferencesRepository.setFloatingDocked(this, true)
            applyFloatingLayout()
        }

        layoutFloatingDockedHandle.setOnClickListener {
            triggerHapticFeedback(HapticType.MODE_SWITCH)
            PreferencesRepository.setFloatingDocked(this, false)
            applyFloatingLayout()
        }

        // 候選字展開格柵 (Grid Expansion)
        btnCandidateExpand = root.findViewById(R.id.btn_candidate_expand)
        layoutCandidateGrid = root.findViewById(R.id.layout_candidate_grid)
        btnCandidateGridClose = root.findViewById(R.id.btn_candidate_grid_close)
        scrollCandidateGrid = root.findViewById(R.id.scroll_candidate_grid)
        containerCandidateGrid = root.findViewById(R.id.container_candidate_grid)
        tvCandidateGridTitle = root.findViewById(R.id.tv_candidate_grid_title)

        btnCandidateExpand?.setOnClickListener {
            if (isCandidateGridOpen) {
                closeCandidateGrid()
            } else {
                openCandidateGrid()
            }
        }
        btnCandidateGridClose?.setOnClickListener {
            closeCandidateGrid()
        }

        // 自建自有詞編輯面板 (Custom Word Builder) 綁定
        layoutCustomWordBuilder = root.findViewById(R.id.layout_custom_word_builder)
        btnWordBuilderConfirm = root.findViewById(R.id.btn_word_builder_confirm)
        btnWordBuilderCancel = root.findViewById(R.id.btn_word_builder_cancel)
        containerWordBuilderChars = root.findViewById(R.id.container_word_builder_chars)
        tvWordBuilderHint = root.findViewById(R.id.tv_word_builder_hint)
        containerWordBuilderHomophones = root.findViewById(R.id.container_word_builder_homophones)

        btnWordBuilderCancel?.setOnClickListener {
            triggerHapticFeedback()
            closeCustomWordBuilder()
        }

        btnToneAll = root.findViewById(R.id.btn_tone_all)
        btnTone1 = root.findViewById(R.id.btn_tone_1)
        btnTone2 = root.findViewById(R.id.btn_tone_2)
        btnTone3 = root.findViewById(R.id.btn_tone_3)
        btnTone4 = root.findViewById(R.id.btn_tone_4)
        btnTone5 = root.findViewById(R.id.btn_tone_5)

        btnToneAll?.setOnClickListener { setToneFilter(null) }
        btnTone1?.setOnClickListener { setToneFilter(' ') }
        btnTone2?.setOnClickListener { setToneFilter('ˊ') }
        btnTone3?.setOnClickListener { setToneFilter('ˇ') }
        btnTone4?.setOnClickListener { setToneFilter('ˋ') }
        btnTone5?.setOnClickListener { setToneFilter('˙') }

        try {
            val tSetupStart = android.os.SystemClock.elapsedRealtime()
            setup12KeyLayout(root)
            setupZhuyinFullLayout(root)
            setupQwertyLayout(root)
            setupSymbolPanel(root)
            setupSideActions(root)
            setupBottomActions(root)
            val setupElapsed = android.os.SystemClock.elapsedRealtime() - tSetupStart

            applyFloatingLayout()

            val tThemeStart = android.os.SystemClock.elapsedRealtime()
            ThemeManager.applyTheme(root, ThemeManager.getCurrentTheme(this))
            val themeElapsed = android.os.SystemClock.elapsedRealtime() - tThemeStart

            updateKeyboardModeUI()
            updateHardwareKeyboardState()

            val totalViewElapsed = android.os.SystemClock.elapsedRealtime() - tViewStart
            android.util.Log.d(
                "BopomofoIME_Perf",
                "[Perf] onCreateInputView 完成: Setup耗時=${setupElapsed}ms, Theme耗時=${themeElapsed}ms, 總耗時=${totalViewElapsed}ms"
            )
        } catch (e: Exception) {
            android.util.Log.e("BopomofoIME", "onCreateInputView 初始化異常", e)
        }
        return root
    }

    /** 九鍵各鍵最近一次按下的（按下前, 按下後）輸入狀態快照，供四向滑動時精準還原 */
    private val swipeRollbackSnapshots =
        arrayOfNulls<Pair<ZhuyinT9Engine.InputSnapshot, ZhuyinT9Engine.InputSnapshot>>(13)

    private fun setup12KeyLayout(root: View) {
        // 顯式開啟主鍵盤容器與 12 鍵區之多點觸控分割 (Multi-touch Split)，確保雙手極速交替跨鍵敲擊不丟失 Pointer
        root.findViewById<ViewGroup>(R.id.layout_main_frame)?.isMotionEventSplittingEnabled = true
        root.findViewById<ViewGroup>(R.id.layout_12key)?.isMotionEventSplittingEnabled = true

        val keyIds = listOf(
            R.id.key_k1 to 1, R.id.key_k2 to 2, R.id.key_k3 to 3,
            R.id.key_k4 to 4, R.id.key_k5 to 5, R.id.key_k6 to 6,
            R.id.key_k7 to 7, R.id.key_k8 to 8, R.id.key_k9 to 9,
            R.id.key_k10 to 10, R.id.key_k11 to 11, R.id.key_k12 to 12
        )

        for ((viewId, keyNum) in keyIds) {
            val btn = root.findViewById<SwipeKeyButton>(viewId) ?: continue
            // 確保每一橫行 LinearLayout 與中間容器皆具備 Multi-touch Split 能力
            (btn.parent as? ViewGroup)?.isMotionEventSplittingEnabled = true
            ((btn.parent as? ViewGroup)?.parent as? ViewGroup)?.isMotionEventSplittingEnabled = true

            // 0ms Press-to-Input：接觸螢幕 (ACTION_DOWN / ACTION_POINTER_DOWN) 即刻結算，時序 100% 嚴格對齊物理接觸順序
            btn.onTapListener = {
                triggerHapticFeedback(HapticType.KEY_PRESS)
                lastUserTypingTime = SystemClock.uptimeMillis()
                dismissHomophonePopup()
                when (currentMode) {
                    KeyboardMode.ZHUYIN -> {
                        engine.currentContextWord = freshContextWord()
                        if (customComposingWord != null || isHomophoneSelectionMode) {
                            customComposingWord = null
                            replacedCharsMap.clear()
                            isHomophoneSelectionMode = false
                            homophoneCharIndex = -1
                        }
                        val stateBefore = engine.captureInputState()
                        if (keyNum == 11) {
                            val (_, candidates) = engine.cycleTone()
                            refreshUI(candidates)
                        } else {
                            val hint = KeyNeighbors.hintFromTouch(
                                keyNum, btn.lastDownX, btn.lastDownY, btn.width.toFloat(), btn.height.toFloat()
                            )
                            engine.pressKey(keyNum, hint)
                            refreshUI(engine.getCandidates())
                            scheduleSlipCorrection()
                        }
                        // 記下此次按下前後的狀態，若隨後滑動則精準還原（不靠 backspace 推算）
                        swipeRollbackSnapshots[keyNum] = stateBefore to engine.captureInputState()
                    }
                    KeyboardMode.NUMBER_SYM -> {
                        commitTextDirectly(getNumberChar(keyNum))
                    }
                    else -> {}
                }
            }

            // 羅盤長按拖選 (Hold >= 200ms & Swipe)：若確認選中注音，自動回滾剛才 0ms DOWN 預按下的該鍵，並無縫上屏滑動注音
            btn.onSwipeListener = { direction ->
                triggerHapticFeedback(HapticType.KEY_PRESS)
                lastUserTypingTime = SystemClock.uptimeMillis()
                dismissHomophonePopup()
                when (currentMode) {
                    KeyboardMode.ZHUYIN -> {
                        val snap = swipeRollbackSnapshots[keyNum]
                        swipeRollbackSnapshots[keyNum] = null
                        if (snap != null && engine.isSameInputState(snap.second)) {
                            // 精準還原到「這一下按鍵之前」的狀態（含聲調、已確認音節），不污染也不誤刪前面的鍵
                            val candidates = engine.restoreInputState(snap.first)
                            refreshUI(candidates)
                            if (!engine.hasComposing()) {
                                clearCandidateBar()
                            }
                        } else if (engine.hasComposing()) {
                            // 保底：期間有其他手指又輸入了鍵，無法整體還原，退回刪除最後一鍵
                            val candidates = engine.backspace()
                            refreshUI(candidates)
                            if (!engine.hasComposing()) {
                                clearCandidateBar()
                            }
                        }
                        val zhuyin = getSwipeZhuyin(keyNum, direction)
                        if (zhuyin != null) commitSwipeSymbol(zhuyin.toString())
                    }
                    KeyboardMode.NUMBER_SYM -> {
                        // 純數字模式不提供英文滑動輸入
                    }
                    else -> {}
                }
            }

            // 提供四方向拖選預覽字符（動態十字指示盤與縮放動畫）
            btn.swipeLabelsProvider = {
                val map = mutableMapOf<SwipeKeyButton.Direction, String>()
                when (currentMode) {
                    KeyboardMode.ZHUYIN -> {
                        for (dir in SwipeKeyButton.Direction.values()) {
                            val zh = getSwipeZhuyin(keyNum, dir)
                            if (zh != null) map[dir] = zh.toString()
                        }
                    }
                    KeyboardMode.NUMBER_SYM -> {
                        // 純數字模式不顯示十字滑動字母指示盤
                    }
                    else -> {}
                }
                map
            }

            // 長按改為由滑動拖選（Drag-to-select）統一處理，不再彈出干擾彈窗
            btn.onLongClickListenerCustom = null
        }
    }


    /**
     * 空白鍵長按快選常用標點（，。？！）
     */
    private fun showQuickPunctuationPopup(anchor: View) {
        val puncts = if (isTraditionalMode()) listOf("，", "。", "！", "？", "……", "：") else listOf(",", ".", "!", "?", "...", ":")
        val popup = android.widget.PopupMenu(this, anchor)
        for ((index, p) in puncts.withIndex()) {
            popup.menu.add(0, index, index, p)
        }
        popup.setOnMenuItemClickListener { item ->
            triggerHapticFeedback()
            val selectedPunct = puncts[item.itemId]
            commitSymbol(selectedPunct)
            true
        }
        popup.show()
    }


    /**
     * 26 鍵英文全鍵盤 (QWERTY Layout - 包含 Shift大小寫切換、退格鍵、逗點、句號)
     */
    private fun setupQwertyLayout(root: View) {
        val rowSymbols = root.findViewById<LinearLayout>(R.id.qwerty_row_symbols)
        val row1 = root.findViewById<LinearLayout>(R.id.qwerty_row_1)
        val row2 = root.findViewById<LinearLayout>(R.id.qwerty_row_2)
        val row3 = root.findViewById<LinearLayout>(R.id.qwerty_row_3)

        val isLand = isPhoneLandscapeMode()
        val splitSpacerWeight = 2.0f

        // 0. 常用數字/符號共用列 (Direct Number/Symbol Row): 1(+) 2(-) 3(*) 4(/) 5(=) 6(() 7()) 8(@) 9(_) 0(&)
        val numSymbols = listOf(
            "1" to "+",
            "2" to "-",
            "3" to "*",
            "4" to "/",
            "5" to "=",
            "6" to "(",
            "7" to ")",
            "8" to "@",
            "9" to "_",
            "0" to "&"
        )
        rowSymbols?.removeAllViews()
        for ((idx, pair) in numSymbols.withIndex()) {
            if (isLand && idx == 5) {
                rowSymbols?.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, splitSpacerWeight)
                })
            }
            rowSymbols?.addView(createQwertyNumberSymbolKey(pair.first, pair.second, 1f))
        }

        val letters1 = listOf("q" to "1", "w" to "2", "e" to "3", "r" to "4", "t" to "5", "y" to "6", "u" to "7", "i" to "8", "o" to "9", "p" to "0")
        val letters2 = listOf("a" to "!", "s" to "?", "d" to "(", "f" to ")", "g" to "[", "h" to "]", "j" to "{", "k" to "}", "l" to "\"")
        val letters3 = listOf("z" to "~", "x" to "\\", "c" to "'", "v" to "<", "b" to ">", "n" to ";", "m" to ":")

        row1?.removeAllViews()
        for ((idx, pair) in letters1.withIndex()) {
            if (isLand && idx == 5) {
                row1?.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, splitSpacerWeight)
                })
            }
            row1?.addView(createQwertyKey(pair.first, 1f, pair.second))
        }

        row2?.removeAllViews()
        if (!isLand) {
            val pad12Px = (12 * resources.displayMetrics.density).toInt()
            row2?.setPadding(pad12Px, 0, pad12Px, 0)
        } else {
            row2?.setPadding(0, 0, 0, 0)
        }
        for ((idx, pair) in letters2.withIndex()) {
            if (isLand && idx == 5) {
                row2?.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, splitSpacerWeight)
                })
            }
            row2?.addView(createQwertyKey(pair.first, 1f, pair.second))
        }

        row3?.removeAllViews()

        // 1. Shift 大小寫切換鍵 (左側)
        val shiftWeight = if (isLand) 1.5f else 1.35f
        val btnShift = Button(this).apply {
            tag = "shift"
            textSize = if (isLand) 15f else 18f
            isAllCaps = false
            includeFontPadding = false
            minHeight = 0
            setPadding(0, 0, 0, 0)
            val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, shiftWeight).apply {
                setMargins(1, 1, 1, 1)
            }
            layoutParams = params
            setOnClickListener {
                triggerHapticFeedback()
                cycleEnglishCase()
            }
        }
        applyShiftStyle(btnShift)
        row3?.addView(btnShift)

        // 2. 字母鍵 Z X C (中央 Spacer) V B N M
        for ((idx, pair) in letters3.withIndex()) {
            if (isLand && idx == 3) {
                row3?.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, splitSpacerWeight)
                })
            }
            row3?.addView(createQwertyKey(pair.first, 1f, pair.second))
        }

        // 3. 右側按鍵：直向模式下此處為退格鍵 ⌫；橫向分離模式下為 ↵ Enter ＋ ⌫
        if (!isLand) {
            row3?.addView(createQwertyDelKey(1.5f))
        } else {
            val enterWeight = 1.5f
            val btnQwertyEnter = Button(this).apply {
                tag = "enter"
                textSize = 15f
                isAllCaps = false
                includeFontPadding = false
                transformationMethod = null
                setLineSpacing(0f, 0.9f)
                minHeight = 0
                setPadding(0, 0, 0, 0)
                setTextColor(ContextCompat.getColor(context, R.color.kb_text_primary))
                setBackgroundResource(R.drawable.bg_key_action)
                val colors = ThemeManager.getThemeColors(this@ZhuyinInputMethodService, ThemeManager.getCurrentTheme(this@ZhuyinInputMethodService))
                text = KeyLabelHelper.formatEnterLabel(this@ZhuyinInputMethodService, colors, isLandscape = true, iconDp = 11f)
                contentDescription = "換行，長按搜尋"
                val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, enterWeight).apply {
                    setMargins(1, 1, 1, 1)
                }
                layoutParams = params
                setOnClickListener {
                    triggerHapticFeedback()
                    performEnterAction()
                }
                setOnLongClickListener {
                    triggerHapticFeedback(HapticType.MODE_SWITCH)
                    performSearchAction()
                    true
                }
            }
            row3?.addView(btnQwertyEnter)
            row3?.addView(createQwertyDelKey(1.5f))
        }

        val currentTheme = ThemeManager.getCurrentTheme(this)
        ThemeManager.applyTheme(layoutQwerty, currentTheme)
    }

    private fun createQwertyDelKey(weight: Float): Button {
        val isLand = isPhoneLandscapeMode()
        return Button(this).apply {
            text = "⌫"
            textSize = if (isLand) 15f else 17f
            isAllCaps = false
            includeFontPadding = false
            minHeight = 0
            setPadding(0, 0, 0, 0)
            setTextColor(ContextCompat.getColor(context, R.color.kb_text_primary))
            setBackgroundResource(R.drawable.bg_key_action)
            val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(1, 1, 1, 1)
            }
            layoutParams = params
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        performBackspace()
                        isRepeatingBackspace = true
                        repeatHandler.postDelayed(backspaceRunnable, INITIAL_REPEAT_DELAY)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        isRepeatingBackspace = false
                        repeatHandler.removeCallbacks(backspaceRunnable)
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun formatNumberSymbolKeyText(num: String, sym: String): CharSequence {
        val isLand = isPhoneLandscapeMode()
        val text = "$num\n$sym"
        val spannable = SpannableString(text)
        val numEnd = num.length
        val symStart = numEnd + 1
        val fullLen = text.length

        val currentTheme = ThemeManager.getCurrentTheme(this)
        val colors = ThemeManager.getThemeColors(this, currentTheme)

        val numSize = if (isLand) 1.15f else 1.30f
        val symSize = if (isLand) 0.65f else 0.70f

        spannable.setSpan(RelativeSizeSpan(numSize), 0, numEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        spannable.setSpan(StyleSpan(Typeface.BOLD), 0, numEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        spannable.setSpan(ForegroundColorSpan(colors.textPrimary), 0, numEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        spannable.setSpan(RelativeSizeSpan(symSize), symStart, fullLen, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        spannable.setSpan(ForegroundColorSpan(colors.textSecondary), symStart, fullLen, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        return spannable
    }

    private fun createQwertyNumberSymbolKey(num: String, sym: String, weight: Float): Button {
        val isLand = isPhoneLandscapeMode()
        return Button(this).apply {
            tag = Pair(num, sym)
            text = formatNumberSymbolKeyText(num, sym)
            textSize = if (isLand) 13f else 15f
            isAllCaps = false
            includeFontPadding = false
            setLineSpacing(0f, 0.82f)
            minHeight = 0
            setPadding(0, 0, 0, 0)
            setTextColor(ContextCompat.getColor(context, R.color.kb_text_primary))
            setBackgroundResource(R.drawable.bg_key_action)
            val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(1, 1, 1, 1)
            }
            layoutParams = params
            setOnClickListener {
                triggerHapticFeedback()
                val now = SystemClock.uptimeMillis()
                if (now - lastNumberKeyTapTime < 280L && lastTappedNumberKey == num) {
                    // 快速雙擊：退格掉前一次輸出的數字，直接上屏對應之下方符號
                    currentInputConnection?.deleteSurroundingText(1, 0)
                    commitTextDirectly(sym)
                    lastNumberKeyTapTime = 0L
                    lastTappedNumberKey = null
                } else {
                    commitTextDirectly(num)
                    lastNumberKeyTapTime = now
                    lastTappedNumberKey = num
                }
            }

            // 長按彈出包含自身符號與關聯拓展符號之選單
            val related = when (sym) {
                "+" -> listOf("=", "±", "++")
                "-" -> listOf("_", "~", "–", "—")
                "*" -> listOf("×", "•", "°", "^")
                "/" -> listOf("÷", "\\", "|")
                "=" -> listOf("≠", "≈", "≤", "≥")
                "(" -> listOf("[", "{", "<", "（", "【")
                ")" -> listOf("]", "}", ">", "）", "】")
                "@" -> listOf("#", "$", "©")
                "_" -> listOf("-", "—")
                "&" -> listOf("%", "$", "§")
                else -> emptyList()
            }
            val fullOptions = listOf(sym) + related
            setOnLongClickListener {
                triggerHapticFeedback()
                lastNumberKeyTapTime = 0L
                lastTappedNumberKey = null
                val popup = android.widget.PopupMenu(this@ZhuyinInputMethodService, this)
                for ((index, item) in fullOptions.withIndex()) {
                    popup.menu.add(0, index, index, item)
                }
                popup.setOnMenuItemClickListener { menuItem ->
                    triggerHapticFeedback()
                    commitTextDirectly(fullOptions[menuItem.itemId])
                    true
                }
                popup.show()
                true
            }
        }
    }

    private fun createQwertyKey(text: String, weight: Float, longClickChar: String? = null): Button {
        val isLand = isPhoneLandscapeMode()
        return Button(this).apply {
            tag = text.lowercase()
            this.text = if (isCapsLock) text.uppercase() else text.lowercase()
            textSize = if (isLand) 15f else 18f
            isAllCaps = false
            includeFontPadding = false
            minHeight = 0
            setPadding(0, 0, 0, 0)
            setTextColor(ContextCompat.getColor(context, R.color.kb_text_primary))
            setBackgroundResource(R.drawable.bg_key)
            val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(1, 1, 1, 1)
            }
            layoutParams = params
            setOnClickListener {
                triggerHapticFeedback()
                val letterToCommit = if (isCapsLock) text.uppercase() else text.lowercase()
                commitTextDirectly(letterToCommit)
                if (englishCaseState == EnglishCaseState.FIRST_UPPER) {
                    englishCaseState = EnglishCaseState.LOWER
                    updateQwertyKeysText()
                    updateKeyboardModeUI()
                }
            }
            if (longClickChar != null) {
                setOnLongClickListener {
                    triggerHapticFeedback()
                    commitTextDirectly(longClickChar)
                    true
                }
            }
        }
    }

    private fun applyShiftStyle(btn: Button) {
        val currentTheme = ThemeManager.getCurrentTheme(this)
        val colors = ThemeManager.getThemeColors(this, currentTheme)
        val density = resources.displayMetrics.density
        val radiusPx = 6f * density
        when (englishCaseState) {
            EnglishCaseState.LOWER -> {
                btn.text = "⇧"
                btn.setTextColor(colors.textPrimary)
                btn.background = ThemeManager.createKeyDrawable(colors.actionKeyBg, colors.keyPressed, colors.stroke, radiusPx)
            }
            EnglishCaseState.FIRST_UPPER -> {
                btn.text = "⬆"
                btn.setTextColor(colors.accent)
                btn.background = ThemeManager.createKeyDrawable(colors.actionKeyBg, colors.keyPressed, colors.stroke, radiusPx)
            }
            EnglishCaseState.ALL_UPPER -> {
                btn.text = "⇪"
                btn.setTextColor(android.graphics.Color.WHITE)
                btn.background = ThemeManager.createKeyDrawable(colors.accent, colors.keyPressed, colors.stroke, radiusPx)
            }
        }
    }

    private fun updateQwertyKeysText() {
        if (!::layoutQwerty.isInitialized) return
        val row1 = layoutQwerty.findViewById<LinearLayout>(R.id.qwerty_row_1)
        if (row1 == null || row1.childCount == 0) {
            setupQwertyLayout(layoutQwerty)
            return
        }
        val row2 = layoutQwerty.findViewById<LinearLayout>(R.id.qwerty_row_2)
        val row3 = layoutQwerty.findViewById<LinearLayout>(R.id.qwerty_row_3)
        val updateRow = { row: LinearLayout? ->
            if (row != null) {
                for (i in 0 until row.childCount) {
                    val child = row.getChildAt(i)
                    if (child is Button) {
                        val t = child.tag
                        if (t is String) {
                            if (t == "shift") {
                                applyShiftStyle(child)
                            } else {
                                child.text = if (isCapsLock) t.uppercase() else t.lowercase()
                            }
                        }
                    }
                }
            }
        }
        updateRow(row1)
        updateRow(row2)
        updateRow(row3)

        val rowSymbols = layoutQwerty.findViewById<LinearLayout>(R.id.qwerty_row_symbols)
        if (rowSymbols != null) {
            for (i in 0 until rowSymbols.childCount) {
                val child = rowSymbols.getChildAt(i)
                if (child is Button) {
                    val pair = child.tag as? Pair<*, *>
                    val num = pair?.first as? String
                    val sym = pair?.second as? String
                    if (num != null && sym != null) {
                        child.text = formatNumberSymbolKeyText(num, sym)
                    }
                }
            }
        }
    }

    private fun cycleEnglishCase() {
        englishCaseState = when (englishCaseState) {
            EnglishCaseState.LOWER -> EnglishCaseState.FIRST_UPPER
            EnglishCaseState.FIRST_UPPER -> EnglishCaseState.ALL_UPPER
            EnglishCaseState.ALL_UPPER -> EnglishCaseState.LOWER
        }
        updateQwertyKeysText()
        updateKeyboardModeUI()
    }

    private var lastAppliedFullLayoutStyle: String? = null

    private fun checkAndApplyFullKeyboardLayout(force: Boolean = false) {
        val root = rootView ?: return
        val style = PreferencesRepository.getFullKeyboardLayoutStyle(this)
        val row1 = root.findViewById<LinearLayout>(R.id.zhuyin_full_row_1)
        val needsRebuild = force ||
                lastAppliedFullLayoutStyle != style ||
                row1 == null ||
                row1.childCount == 0

        if (needsRebuild) {
            setupZhuyinFullLayout(root)
        }
    }

    data class FullKeySpec(
        val zhuyin: Char,
        val sub: String,
        val left: String,
        val right: String
    )

    private fun createZhuyinFullCompassKey(spec: FullKeySpec, weight: Float = 1f): com.bopomofo.t9ime.ui.ZhuyinFullCompassKey {
        return com.bopomofo.t9ime.ui.ZhuyinFullCompassKey(this).apply {
            primaryText = spec.zhuyin.toString()
            subText = spec.sub
            leftOption = spec.left
            rightOption = spec.right
            val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(1, 1, 1, 1)
            }
            layoutParams = params
            onCommitZhuyin = { ch ->
                triggerHapticFeedback()
                handleZhuyinFullKey(ch)
            }
            onCommitDirectText = { txt ->
                triggerHapticFeedback()
                commitTextDirectly(txt)
            }
        }
    }

    /**
     * 41 鍵大千注音全鍵盤配置 (符合 Gboard 視覺與功能標準)：
     * Row 1: ㄅ(1) ㄉ(2) ˇ(3) ˋ(4) ㄓ(5) ˊ(6) ˙(7) ㄚ(8) ㄞ(9) ㄢ(0)
     * Row 2: ㄆ(q) ㄊ(w) ㄍ(e) ㄐ(r) ㄔ(t) ㄗ(y) ㄧ(u) ㄛ(i) ㄟ(o) ㄣ(p)
     * Row 3: ㄇ(a) ㄋ(s) ㄎ(d) ㄑ(f) ㄕ(g) ㄘ(h) ㄨ(j) ㄜ(k) ㄠ(l) ㄤ(:)
     * Row 4: ㄈ(z) ㄌ(x) ㄏ(c) ㄒ(v) ㄖ(b) ㄙ(n) ㄩ(m) ㄝ(…) ㄡ(!) ㄥ(?)
     * 底欄: [?123] [，] [9鍵·繁] [空白(注音)] [ㄦ(-)] [⌫] [↵]
     */
    private fun setupZhuyinFullLayout(root: View) {
        val row1 = root.findViewById<LinearLayout>(R.id.zhuyin_full_row_1) ?: return
        val row2 = root.findViewById<LinearLayout>(R.id.zhuyin_full_row_2) ?: return
        val row3 = root.findViewById<LinearLayout>(R.id.zhuyin_full_row_3) ?: return
        val row4 = root.findViewById<LinearLayout>(R.id.zhuyin_full_row_4) ?: return

        row1.removeAllViews()
        row2.removeAllViews()
        row3.removeAllViews()
        row4.removeAllViews()

        val layoutStyle = PreferencesRepository.getFullKeyboardLayoutStyle(this)
        lastAppliedFullLayoutStyle = layoutStyle
        val isGboardStyle = (layoutStyle == PreferencesRepository.STYLE_GBOARD)

        val r1 = listOf(
            FullKeySpec('ㄅ', "1", "！", "1"),
            FullKeySpec('ㄉ', "2", "@", "2"),
            FullKeySpec('ˇ', "3", "#", "3"),
            FullKeySpec('ˋ', "4", "$", "4"),
            FullKeySpec('ㄓ', "5", "%", "5"),
            FullKeySpec('ˊ', "6", "^", "6"),
            FullKeySpec('˙', "7", "&", "7"),
            FullKeySpec('ㄚ', "8", "*", "8"),
            FullKeySpec('ㄞ', "9", "(", "9"),
            FullKeySpec('ㄢ', "0", ")", "0")
        )

        val r2 = listOf(
            FullKeySpec('ㄆ', "q", "Q", "q"),
            FullKeySpec('ㄊ', "w", "W", "w"),
            FullKeySpec('ㄍ', "e", "E", "e"),
            FullKeySpec('ㄐ', "r", "R", "r"),
            FullKeySpec('ㄔ', "t", "T", "t"),
            FullKeySpec('ㄗ', "y", "Y", "y"),
            FullKeySpec('ㄧ', "u", "U", "u"),
            FullKeySpec('ㄛ', "i", "I", "i"),
            FullKeySpec('ㄟ', "o", "O", "o"),
            FullKeySpec('ㄣ', "p", "P", "p")
        )

        val r3 = listOf(
            FullKeySpec('ㄇ', "a", "A", "a"),
            FullKeySpec('ㄋ', "s", "S", "s"),
            FullKeySpec('ㄎ', "d", "D", "d"),
            FullKeySpec('ㄑ', "f", "F", "f"),
            FullKeySpec('ㄕ', "g", "G", "g"),
            FullKeySpec('ㄘ', "h", "H", "h"),
            FullKeySpec('ㄨ', "j", "J", "j"),
            FullKeySpec('ㄜ', "k", "K", "k"),
            FullKeySpec('ㄠ', "l", "L", "l"),
            FullKeySpec('ㄤ', ":", ";", ":")
        )

        val r4 = mutableListOf(
            FullKeySpec('ㄈ', "z", "Z", "z"),
            FullKeySpec('ㄌ', "x", "X", "x"),
            FullKeySpec('ㄏ', "c", "C", "c"),
            FullKeySpec('ㄒ', "v", "V", "v"),
            FullKeySpec('ㄖ', "b", "B", "b"),
            FullKeySpec('ㄙ', "n", "N", "n"),
            FullKeySpec('ㄩ', "m", "M", "m"),
            FullKeySpec('ㄝ', "…", "……", "…"),
            FullKeySpec('ㄡ', "!", "！", "!"),
            FullKeySpec('ㄥ', "?", "？", "?")
        )

        if (!isGboardStyle) {
            // 電腦大千風格：ㄦ 在第 4 排最右邊
            r4.add(FullKeySpec('ㄦ', "-", "~", "-"))
        }

        val isLand = isPhoneLandscapeMode()
        val splitSpacerWeight = 2.0f

        val addRowKeys = { row: LinearLayout, keys: List<FullKeySpec>, splitIndex: Int, appendDel: Boolean ->
            for ((index, spec) in keys.withIndex()) {
                if (isLand && index == splitIndex) {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, splitSpacerWeight)
                    })
                }
                row.addView(createZhuyinFullCompassKey(spec, 1f))
            }
            if (appendDel) {
                row.addView(createZhuyinFullDelKey(1.2f))
            }
        }

        // Gboard 風格：退格鍵在底欄；PC 風格：退格鍵在第 1 排右側
        addRowKeys(row1, r1, 5, !isGboardStyle)
        addRowKeys(row2, r2, 5, false)
        addRowKeys(row3, r3, 5, false)
        addRowKeys(row4, r4, 5, false)

        val currentTheme = ThemeManager.getCurrentTheme(this)
        ThemeManager.applyTheme(layoutZhuyinFull, currentTheme)
    }

    private fun createZhuyinFullKey(ch: Char, weight: Float, longClickChar: String? = null): Button {
        val boldTf = FontCache.getBopomofoBoldTypeface(this) ?: android.graphics.Typeface.defaultFromStyle(android.graphics.Typeface.BOLD)
        val isLand = isPhoneLandscapeMode()
        return Button(this).apply {
            text = ch.toString()
            textSize = if (isLand) 15f else 17f
            isAllCaps = false
            includeFontPadding = false
            minHeight = 0
            setPadding(0, 0, 0, 0)
            compoundDrawablePadding = 0
            typeface = boldTf
            paint.isFakeBoldText = true
            textLocale = java.util.Locale.TRADITIONAL_CHINESE
            setTextColor(ContextCompat.getColor(context, R.color.kb_text_primary))
            setBackgroundResource(R.drawable.bg_key)
            val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(1, 1, 1, 1)
            }
            layoutParams = params
            setOnClickListener {
                triggerHapticFeedback()
                handleZhuyinFullKey(ch)
            }
            if (longClickChar != null) {
                setOnLongClickListener {
                    triggerHapticFeedback()
                    commitTextDirectly(longClickChar)
                    true
                }
            }
        }
    }

    private fun createZhuyinFullDelKey(weight: Float): Button {
        val isLand = isPhoneLandscapeMode()
        return Button(this).apply {
            text = "⌫"
            textSize = if (isLand) 15f else 17f
            isAllCaps = false
            includeFontPadding = false
            minHeight = 0
            setPadding(0, 0, 0, 0)
            setTextColor(ContextCompat.getColor(context, R.color.kb_text_primary))
            setBackgroundResource(R.drawable.bg_key_action)
            val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(1, 1, 1, 1)
            }
            layoutParams = params
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        triggerHapticFeedback()
                        performBackspace()
                        isRepeatingBackspace = true
                        repeatHandler.postDelayed(backspaceRunnable, INITIAL_REPEAT_DELAY)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        isRepeatingBackspace = false
                        repeatHandler.removeCallbacks(backspaceRunnable)
                        true
                    }
                    else -> false
                }
            }
        }
    }


    private fun handleZhuyinFullKey(ch: Char) {
        lastUserTypingTime = SystemClock.uptimeMillis()
        dismissHomophonePopup()
        engine.currentContextWord = freshContextWord()
        if (customComposingWord != null || isHomophoneSelectionMode) {
            customComposingWord = null
            replacedCharsMap.clear()
            isHomophoneSelectionMode = false
            homophoneCharIndex = -1
        }

        fullZhuyinBuffer.append(ch)
        updateComposingPreviewFull()

        val candidates = engine.searchFullZhuyin(fullZhuyinBuffer.toString())
        refreshUI(candidates)
    }

    private fun updateComposingPreviewFull() {
        if (fullZhuyinBuffer.isEmpty()) {
            if (!shouldBypassInlineComposing()) {
                currentInputConnection?.setComposingText("", 1)
                currentInputConnection?.finishComposingText()
            }
            return
        }
        if (!shouldBypassInlineComposing()) {
            val preview = fullZhuyinBuffer.toString()
            val finalPreview = if (isSimplified) ChineseConverter.toSimplified(preview) else preview
            currentInputConnection?.setComposingText(finalPreview, 1)
        }
    }

    private fun setupSymbolPanel(root: View) {
        symbolPanelController = SymbolPanelController(this, object : SymbolPanelController.Callback {
            override fun onCommitText(text: String) {
                flushComposing()   // 組字中從符號面板選符號：先送出組字，不可被符號蓋掉
                commitTextDirectly(text)
            }
            override fun onCommitProcessedText(text: String) = commitProcessedText(text)
            override fun onSafeCommitText(text: String) { safeCommitText(text) }
            override fun onPerformEnter() = performEnterAction()
            override fun onPerformSearch() = performSearchAction()
            override fun onSendDpadKey(keyCode: Int) = sendDpadKey(keyCode)
            override fun onPerformContextMenuAction(actionId: Int) {
                currentInputConnection?.performContextMenuAction(actionId)
            }
            override fun onTriggerHaptic(type: HapticType) = triggerHapticFeedback(type)
            override fun onShowPanel() {
                layout12Key.visibility = View.GONE
                layoutQwerty.visibility = View.GONE
                if (::layoutHandwriting.isInitialized) layoutHandwriting.visibility = View.GONE
                if (::layoutZhuyinFull.isInitialized) layoutZhuyinFull.visibility = View.GONE
            }
            override fun onHidePanel() {
                updateKeyboardModeUI()
            }
            override fun isPasswordField(): Boolean = isCurrentInputPassword()
        })
        symbolPanelController.setup(root)
        setupVoiceInput(root)
    }

    private fun setupVoiceInput(root: View) {
        layoutVoiceIndicator = root.findViewById(R.id.layout_voice_indicator)
        tvVoiceText = root.findViewById(R.id.tv_voice_text)
        btnVoiceStop = root.findViewById(R.id.btn_voice_stop)
        btnVoiceCancel = root.findViewById(R.id.btn_voice_cancel)

        val copyLogListener = View.OnClickListener {
            com.bopomofo.t9ime.voice.VoiceLogger.copyToClipboard(this)
        }
        tvVoiceText?.setOnClickListener(copyLogListener)

        btnVoiceStop?.setOnClickListener {
            triggerHapticFeedback(HapticType.KEY_PRESS)
            voiceInputController?.stopListening()
        }

        btnVoiceCancel?.setOnClickListener {
            triggerHapticFeedback(HapticType.KEY_PRESS)
            voiceInputController?.cancel()
            applyDrawerIdleLabel()
            layoutVoiceIndicator?.visibility = View.GONE
        }

        // 長按左上角「✛」號按鈕啟動語音輸入
        btnSymbolDrawer.setOnLongClickListener {
            com.bopomofo.t9ime.voice.VoiceLogger.i("使用者長按左上角「✛」號，啟動語音辨識...")
            triggerHapticFeedback(HapticType.KEY_PRESS)
            startVoiceInput()
            true
        }

        if (voiceInputController == null) {
            voiceInputController = com.bopomofo.t9ime.voice.VoiceInputController(this, object : com.bopomofo.t9ime.voice.VoiceInputCallback {
                override fun onVoiceStateChanged(isListening: Boolean, promptText: String) {
                    mainHandler.post {
                        if (isListening) {
                            btnSymbolDrawer.text = "Mic"
                            layoutVoiceIndicator?.visibility = View.VISIBLE
                            tvVoiceText?.text = promptText
                        } else {
                            applyDrawerIdleLabel()
                            layoutVoiceIndicator?.visibility = View.GONE
                        }
                    }
                }

                override fun onVoiceRmsChanged(rmsdB: Float) {
                    mainHandler.post {
                        if (voiceInputController?.isListening == true) {
                            val level = when {
                                rmsdB > 8f -> " ▃▅▇"
                                rmsdB > 4f -> " ▃▅ "
                                rmsdB > 1f -> " ▂  "
                                else -> ""
                            }
                            val current = tvVoiceText?.text?.toString() ?: ""
                            if (current.startsWith("🎙️")) {
                                tvVoiceText?.text = "🎙️ 正在聆聽，請說話...$level"
                            }
                        }
                    }
                }

                override fun onVoicePartialResult(partialText: String) {
                    mainHandler.post {
                        tvVoiceText?.text = "「$partialText」"
                    }
                }

                override fun onVoiceResult(text: String) {
                    mainHandler.post {
                        com.bopomofo.t9ime.voice.VoiceLogger.i("語音辨識成功上屏: $text")
                        triggerHapticFeedback(HapticType.KEY_PRESS)
                        applyDrawerIdleLabel()
                        layoutVoiceIndicator?.visibility = View.GONE
                        // 直接上屏
                        currentInputConnection?.commitText(text, 1)
                    }
                }

                override fun onVoiceError(errorMsg: String) {
                    mainHandler.post {
                        applyDrawerIdleLabel()
                        tvVoiceText?.text = "$errorMsg (點擊複製Log)"
                        // 延長停留時間至 5 秒，方便使用者點擊複製 Log
                        mainHandler.postDelayed({
                            layoutVoiceIndicator?.visibility = View.GONE
                        }, 5000)
                    }
                }
            })
            voiceInputController?.register()
        }
    }

    private fun startVoiceInput() {
        if (isCurrentInputPassword()) {
            com.bopomofo.t9ime.voice.VoiceLogger.w("當前為密碼輸入框，禁止語音輸入")
            return
        }
        if (::engine.isInitialized && engine.hasComposing()) {
            engine.clear()
            currentInputConnection?.finishComposingText()
            clearCandidateBar()
        }
        if (fullZhuyinBuffer.isNotEmpty()) {
            fullZhuyinBuffer.clear()
            currentInputConnection?.finishComposingText()
            clearCandidateBar()
        }
        voiceInputController?.startListening()
    }

    private fun showSymbolPanel() {
        if (::symbolPanelController.isInitialized) {
            symbolPanelController.showSymbolPanel()
        }
    }

    private fun hideSymbolPanel() {
        if (::symbolPanelController.isInitialized) {
            symbolPanelController.hideSymbolPanel()
        }
    }

    private fun switchSymbolTab(tab: SymbolTab) {
        if (::symbolPanelController.isInitialized) {
            symbolPanelController.switchSymbolTab(tab)
        }
    }

    private fun Int.dpToPx(): Int = (this * resources.displayMetrics.density).toInt()

    private fun sendDpadKey(keyCode: Int) {
        currentInputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        currentInputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private lateinit var btnSym1: Button
    private lateinit var btnSym2: Button
    private lateinit var btnSym3: Button
    private lateinit var btnSym4: Button
    private lateinit var btnSym5: Button
    private lateinit var btnComma: Button
    private lateinit var btnPeriod: Button
    private lateinit var btnSymAt: Button
    private var btnClear: Button? = null

    private fun setupSideActions(root: View) {
        btnSym1 = root.findViewById(R.id.btn_sym_1)
        btnSym2 = root.findViewById(R.id.btn_sym_2)
        btnSym3 = root.findViewById(R.id.btn_sym_3)
        btnSym4 = root.findViewById(R.id.btn_sym_4)
        btnSym5 = root.findViewById(R.id.btn_sym_5)
        btnSymAt = root.findViewById(R.id.btn_sym_at)

        updateSymbolsDisplay()

        // @ / Enter 按鈕 (最下排右側按鈕)：
        // 在注音/手寫/數字模式下均為換行 (ENTER) 鍵，其他模式輸出 @
        btnSymAt.setOnClickListener {
            triggerHapticFeedback()
            when (currentMode) {
                KeyboardMode.ZHUYIN, KeyboardMode.HANDWRITING, KeyboardMode.NUMBER_SYM -> {
                    performEnterAction()
                }
                else -> commitSymbol("@")
            }
        }
        btnSymAt.setOnLongClickListener {
            when (currentMode) {
                KeyboardMode.ZHUYIN, KeyboardMode.HANDWRITING, KeyboardMode.NUMBER_SYM -> {
                    triggerHapticFeedback(HapticType.MODE_SWITCH)
                    performSearchAction()
                    true
                }
                else -> false
            }
        }

        val btnBackspace = root.findViewById<Button>(R.id.btn_backspace)
        btnBackspace?.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    performBackspace()
                    isRepeatingBackspace = true
                    repeatHandler.postDelayed(backspaceRunnable, INITIAL_REPEAT_DELAY)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    isRepeatingBackspace = false
                    repeatHandler.removeCallbacks(backspaceRunnable)
                    true
                }
                else -> false
            }
        }

        // 清空 / @ 按鈕 (中間排右側按鈕)：NUMBER_SYM 模式下改為 @ 符號輸入，注音模式下為清空
        btnClear = root.findViewById(R.id.btn_clear)
        btnClear?.setOnClickListener {
            triggerHapticFeedback()
            when (currentMode) {
                KeyboardMode.NUMBER_SYM -> {
                    commitSymbol("@")
                }
                else -> {
                    engine.clear()
                    lastCommittedWord = null
                    if (!shouldBypassInlineComposing()) {
                        currentInputConnection?.setComposingText("", 1)
                    }
                    refreshUI(emptyList())
                }
            }
        }
    }

    /**
     * Enter 鍵動作處理：
     * - 若處於組字未決定狀態（hasComposing），按下 Enter 視為確認（上屏首選字/預測句子），不換行。
     * - 若無組字狀態，則送出正常的換行 (KEYCODE_ENTER) 事件。
     */
    private fun performEnterAction() {
        if (!commitTopCandidate()) {
            // 換行或送出：之後的退格刪的不再是前面的詞，也不該把上一則訊息的最後一詞接到下一則
            engine.learnBarrier()
            ignoreRevokeBackspaces = 0
            lastCommittedWord = null
            val ic = currentInputConnection
            val info = currentInputEditorInfo
            val inputType = info?.inputType ?: 0
            val imeOptions = info?.imeOptions ?: 0

            val isMultiLine = (inputType and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
            val noEnterAction = (imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
            val imeAction = imeOptions and android.view.inputmethod.EditorInfo.IME_MASK_ACTION

            // 若為多行輸入框（如 Telegram / LINE 聊天框）或標記 NO_ENTER_ACTION，一律安全換行，絕不收起鍵盤
            if (isMultiLine || noEnterAction) {
                ic?.commitText("\n", 1)
                return
            }

            // 單行輸入框且指定具體動作（搜尋、前往、完成等）才執行 Action
            if (ic != null && imeAction != android.view.inputmethod.EditorInfo.IME_ACTION_NONE &&
                imeAction != android.view.inputmethod.EditorInfo.IME_ACTION_UNSPECIFIED) {
                if (ic.performEditorAction(imeAction)) return
            }
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
    }

    /**
     * Enter 長按：啟動搜尋（聊天框等多行輸入框按 Enter 只會換行，沒有辦法觸發搜尋/前往）。
     * 先把組字中的內容上屏，再依序嘗試：欄位自己指定的動作（搜尋、前往、送出…）→ 搜尋動作 → 搜尋鍵。
     */
    private fun performSearchAction() {
        flushComposing()   // 先確認組字，不換行
        engine.learnBarrier()
        ignoreRevokeBackspaces = 0
        lastCommittedWord = null
        val ic = currentInputConnection ?: return
        val imeAction = (currentInputEditorInfo?.imeOptions ?: 0) and android.view.inputmethod.EditorInfo.IME_MASK_ACTION
        val fieldAction = imeAction != android.view.inputmethod.EditorInfo.IME_ACTION_NONE &&
            imeAction != android.view.inputmethod.EditorInfo.IME_ACTION_UNSPECIFIED
        if (fieldAction && ic.performEditorAction(imeAction)) return
        if (ic.performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)) return
        sendDownUpKeyEvents(KeyEvent.KEYCODE_SEARCH)
    }

    private fun isTraditionalMode(): Boolean {
        // 只要不是簡體模式，逗號/句號就輸出全形（適用注音、數字、手寫模式）
        // 英文模式下強制半形
        return when (currentMode) {
            KeyboardMode.ENGLISH_QWERTY -> false
            else -> !isSimplified
        }
    }


    private fun setupBottomActions(root: View) {
        btnComma = root.findViewById(R.id.btn_comma)
        btnPeriod = root.findViewById(R.id.btn_period)

        // 1. 123 數字/符號模式切換（長按打開設定）
        btnMode123.includeFontPadding = false
        btnMode123.setOnClickListener {
            triggerHapticFeedback()
            if (currentMode == KeyboardMode.NUMBER_SYM) {
                currentMode = lastChineseMode
            } else {
                if (currentMode == KeyboardMode.ZHUYIN || currentMode == KeyboardMode.ZHUYIN_FULL) {
                    lastChineseMode = currentMode
                }
                currentMode = KeyboardMode.NUMBER_SYM
            }
            engine.clear()
            fullZhuyinBuffer.clear()
            lastCommittedWord = null
            if (!shouldBypassInlineComposing()) {
                currentInputConnection?.setComposingText("", 1)
            }
            refreshUI(emptyList())
            updateKeyboardModeUI()
        }
        btnMode123.setOnLongClickListener {
            triggerHapticFeedback(HapticType.MODE_SWITCH)
            openSettings()
            true
        }

        // 2. 左側鍵（數字模式下為括號雙向滑動鍵）
        btnQwertyToggle.allowFastFlick = true
        btnQwertyToggle.onTapListener = {
            triggerHapticFeedback()
            commitTextDirectly("()")
            sendDpadKey(KeyEvent.KEYCODE_DPAD_LEFT)
        }
        btnQwertyToggle.onSwipeListener = { direction ->
            triggerHapticFeedback()
            when (direction) {
                SwipeKeyButton.Direction.LEFT -> {
                    val lBracket = if (isTraditionalMode()) "（" else "("
                    commitSymbol(lBracket)
                }
                SwipeKeyButton.Direction.RIGHT -> {
                    val rBracket = if (isTraditionalMode()) "）" else ")"
                    commitSymbol(rBracket)
                }
                else -> {}
            }
        }

        // 3. 右下角模式樞紐鍵 (中: 9鍵↔全鍵盤, 長按繁簡; 英: 大小寫三態; 數字: 切英文)
        btnLangToggle.setOnClickListener {
            triggerHapticFeedback()
            when (currentMode) {
                KeyboardMode.ZHUYIN -> {
                    lastChineseMode = KeyboardMode.ZHUYIN_FULL
                    currentMode = KeyboardMode.ZHUYIN_FULL
                    engine.clear()
                    fullZhuyinBuffer.clear()
                    currentInputConnection?.setComposingText("", 1)
                    refreshUI(emptyList())
                    updateKeyboardModeUI()
                }
                KeyboardMode.ZHUYIN_FULL -> {
                    lastChineseMode = KeyboardMode.ZHUYIN
                    currentMode = KeyboardMode.ZHUYIN
                    engine.clear()
                    fullZhuyinBuffer.clear()
                    currentInputConnection?.setComposingText("", 1)
                    refreshUI(emptyList())
                    updateKeyboardModeUI()
                }
                KeyboardMode.ENGLISH_QWERTY -> {
                    currentInputConnection?.commitText("'", 1)
                }
                KeyboardMode.NUMBER_SYM -> {
                    currentMode = KeyboardMode.ENGLISH_QWERTY
                    engine.clear()
                    fullZhuyinBuffer.clear()
                    currentInputConnection?.setComposingText("", 1)
                    refreshUI(emptyList())
                    updateKeyboardModeUI()
                }
                KeyboardMode.HANDWRITING -> {
                    performBackspace()
                }
            }
        }

        btnLangToggle.setOnLongClickListener {
            if (currentMode == KeyboardMode.ENGLISH_QWERTY) {
                triggerHapticFeedback(HapticType.MODE_SWITCH)
                showEnglishAbbrevPopup(btnLangToggle)
                return@setOnLongClickListener true
            }
            triggerHapticFeedback(HapticType.MODE_SWITCH)
            isSimplified = !isSimplified
            val modeName = if (isSimplified) "簡體中文" else "繁體中文"
            android.widget.Toast.makeText(this, "已切換為：$modeName", android.widget.Toast.LENGTH_SHORT).show()
            updateKeyboardModeUI()
            if (engine.hasComposing() || fullZhuyinBuffer.isNotEmpty()) {
                val cands = if (currentMode == KeyboardMode.ZHUYIN_FULL) engine.searchFullZhuyin(fullZhuyinBuffer.toString()) else engine.getCandidates()
                refreshUI(cands)
            }
            true
        }

        btnSpaceSwipe.allowFastFlick = true
        btnSpaceSwipe.transformationMethod = null
        btnSpaceSwipe.includeFontPadding = false
        btnSpaceSwipe.setLineSpacing(0f, 0.9f)

        // 4. 空白鍵四向滑動指示盤（左右滑中英切換，上滑手寫）
        btnSpaceSwipe.swipeLabelsProvider = {
            when (currentMode) {
                KeyboardMode.ZHUYIN, KeyboardMode.ZHUYIN_FULL -> mapOf(
                    SwipeKeyButton.Direction.LEFT to "英文",
                    SwipeKeyButton.Direction.RIGHT to "英文",
                    SwipeKeyButton.Direction.UP to "手寫"
                )
                KeyboardMode.ENGLISH_QWERTY -> mapOf(
                    SwipeKeyButton.Direction.LEFT to "中文",
                    SwipeKeyButton.Direction.RIGHT to "中文",
                    SwipeKeyButton.Direction.UP to "手寫"
                )
                KeyboardMode.HANDWRITING -> mapOf(
                    SwipeKeyButton.Direction.LEFT to "中文",
                    SwipeKeyButton.Direction.RIGHT to "英文"
                )
                KeyboardMode.NUMBER_SYM -> mapOf(
                    SwipeKeyButton.Direction.LEFT to "中文",
                    SwipeKeyButton.Direction.RIGHT to "中文",
                    SwipeKeyButton.Direction.UP to "手寫"
                )
            }
        }

        btnSpaceSwipe.onTapListener = {
            triggerHapticFeedback()
            if (!commitTopCandidate()) {
                commitTextDirectly(" ")
                lastCommittedWord = null
            }
        }

        btnSpaceSwipe.onSwipeListener = { direction ->
            triggerHapticFeedback()
            if (currentMode == KeyboardMode.ZHUYIN || currentMode == KeyboardMode.ZHUYIN_FULL) {
                lastChineseMode = currentMode
            }
            engine.clear()
            fullZhuyinBuffer.clear()
            currentInputConnection?.setComposingText("", 1)
            refreshUI(emptyList())

            when (direction) {
                SwipeKeyButton.Direction.UP -> {
                    // 往上滑：開啟手寫輸入
                    currentMode = KeyboardMode.HANDWRITING
                }
                SwipeKeyButton.Direction.RIGHT, SwipeKeyButton.Direction.LEFT -> {
                    // 左右滑：純粹的中英互切
                    currentMode = when (currentMode) {
                        KeyboardMode.ZHUYIN, KeyboardMode.ZHUYIN_FULL -> KeyboardMode.ENGLISH_QWERTY
                        KeyboardMode.ENGLISH_QWERTY -> lastChineseMode
                        KeyboardMode.HANDWRITING -> if (direction == SwipeKeyButton.Direction.LEFT) lastChineseMode else KeyboardMode.ENGLISH_QWERTY
                        KeyboardMode.NUMBER_SYM -> lastChineseMode
                    }
                }
                SwipeKeyButton.Direction.DOWN -> {
                    // 保留未指派或維持原狀
                }
            }

            if (currentMode == KeyboardMode.HANDWRITING && ::handwritingCanvas.isInitialized) {
                handwritingCanvas.clearCanvas()
            }

            updateKeyboardModeUI()
        }

        // 空白鍵長按快選常用標點（，。？！……：）
        btnSpaceSwipe.onLongClickListenerCustom = {
            triggerHapticFeedback()
            showQuickPunctuationPopup(btnSpaceSwipe)
        }

        // 逗點與句號 (數字模式半形「,」與「:」；注音繁體全形，簡體/英文半形)
        btnComma.setOnClickListener {
            triggerHapticFeedback()
            val sym = if (currentMode == KeyboardMode.NUMBER_SYM) "," else if (isTraditionalMode()) "，" else ","
            commitSymbol(sym)
        }
        btnPeriod.setOnClickListener {
            triggerHapticFeedback()
            val sym = if (currentMode == KeyboardMode.NUMBER_SYM) "%" else if (isTraditionalMode()) "。" else "."
            commitSymbol(sym)
        }
    }

    private fun openSettings() {
        triggerHapticFeedback()
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(intent)
    }

    private fun formatMode123Label(mainText: String): CharSequence {
        val colors = ThemeManager.getThemeColors(this, ThemeManager.getCurrentTheme(this))
        return KeyLabelHelper.formatMainWithIconHint(this, colors, mainText, R.drawable.ic_gear_hint, isPhoneLandscapeMode(), mainScale = 0.88f)
    }

    /** ✛ 鍵閒置時的標籤：主符號 + 灰色麥克風（長按啟動語音輸入），樣式同 Enter／123 */
    private fun applyDrawerIdleLabel() {
        val colors = ThemeManager.getThemeColors(this, ThemeManager.getCurrentTheme(this))
        btnSymbolDrawer.transformationMethod = null
        btnSymbolDrawer.includeFontPadding = false
        btnSymbolDrawer.setLineSpacing(0f, 0.9f)
        btnSymbolDrawer.text = KeyLabelHelper.formatMainWithIconHint(this, colors, "✛", R.drawable.ic_mic_hint, isPhoneLandscapeMode())
        btnSymbolDrawer.contentDescription = "符號，長按語音輸入"
    }

    private fun formatSpaceChineseSubModeLabel(
        current: String,
        isCompact: Boolean = false
    ): CharSequence {
        val isLand = isPhoneLandscapeMode()
        if (isLand) {
            // 橫向模式使用單行「中文 空白」，徹底消除垂直裁切
            val line2 = if (current == "English") "Space" else "空白"
            val fullText = "$current  $line2"
            val spannable = SpannableString(fullText)
            val primaryColor = ContextCompat.getColor(this, R.color.kb_text_primary)
            val secondaryColor = ContextCompat.getColor(this, R.color.kb_text_secondary)
            spannable.setSpan(StyleSpan(Typeface.BOLD), 0, current.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            spannable.setSpan(ForegroundColorSpan(primaryColor), 0, current.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            spannable.setSpan(RelativeSizeSpan(0.68f), current.length, fullText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            spannable.setSpan(ForegroundColorSpan(secondaryColor), current.length, fullText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return spannable
        }
        // 直向模式保持簡潔雙行
        val line1 = current
        val line2 = if (current == "English") "Space" else "空白"
        val fullText = "$line1\n$line2"
        val spannable = SpannableString(fullText)

        val primaryColor = ContextCompat.getColor(this, R.color.kb_text_primary)
        val secondaryColor = ContextCompat.getColor(this, R.color.kb_text_secondary)

        // 精緻化字級：避免「空白」、「Space」過大超出按鈕邊界
        val mainSize = when {
            isCompact -> 1.05f
            current == "English" -> 1.05f
            else -> 1.15f
        }
        val line2Size = when {
            isCompact -> 0.50f
            current == "English" -> 0.52f
            else -> 0.55f
        }

        // 第一行主語言：大號、加粗、主色
        spannable.setSpan(RelativeSizeSpan(mainSize), 0, line1.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        spannable.setSpan(StyleSpan(Typeface.BOLD), 0, line1.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        spannable.setSpan(ForegroundColorSpan(primaryColor), 0, line1.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        // 第二行空白：次色、較小字號
        val line2Start = line1.length + 1
        spannable.setSpan(RelativeSizeSpan(line2Size), line2Start, fullText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        spannable.setSpan(ForegroundColorSpan(secondaryColor), line2Start, fullText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        return spannable
    }


    private fun formatAbbrevLabel(): CharSequence {
        val isLand = isPhoneLandscapeMode()
        val line1 = "'"
        val line2 = "常用縮寫"
        val fullText = "$line1\n$line2"
        val spannable = SpannableString(fullText)
        val split = line1.length
        val currentTheme = ThemeManager.getCurrentTheme(this)
        val themeColors = ThemeManager.getThemeColors(this, currentTheme)
        val primaryColor = themeColors.textPrimary
        val secondaryColor = themeColors.textSecondary

        val mainSize = if (isLand) 1.10f else 1.40f
        val subSize = if (isLand) 0.48f else 0.55f

        spannable.setSpan(RelativeSizeSpan(mainSize), 0, split, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        spannable.setSpan(StyleSpan(Typeface.BOLD), 0, split, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        spannable.setSpan(ForegroundColorSpan(primaryColor), 0, split, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        spannable.setSpan(RelativeSizeSpan(subSize), split + 1, fullText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        spannable.setSpan(ForegroundColorSpan(secondaryColor), split + 1, fullText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return spannable
    }

    /**
     * 英文鍵盤右下角縮寫鍵彈出選單
     */
    private fun showEnglishAbbrevPopup(anchor: View) {
        val abbrevs = listOf(
            ".com", ".tw", "@gmail.com", ".org", ".net", ".io",
            "e.g.", "i.e.", "etc.", "asap", "btw", "fyi", "thx", "pls"
        )
        val popup = android.widget.PopupMenu(this, anchor)
        for ((index, item) in abbrevs.withIndex()) {
            popup.menu.add(0, index, index, item)
        }
        val snippetMenuId = 1000
        popup.menu.add(0, snippetMenuId, 99, "📋 開啟常用短語庫...")

        popup.setOnMenuItemClickListener { menuItem ->
            triggerHapticFeedback()
            if (menuItem.itemId == snippetMenuId) {
                showSymbolPanel()
                switchSymbolTab(SymbolTab.SNIPPET)
            } else {
                val text = menuItem.title.toString()
                currentInputConnection?.commitText(text, 1)
            }
            true
        }
        popup.show()
    }

    private fun updateKeyboardModeUI() {
        applyAdaptiveKeyboardHeight()
        if (::symbolPanelController.isInitialized) symbolPanelController.hide(notify = false)

        btnMode123.transformationMethod = null
        btnMode123.includeFontPadding = false
        btnMode123.setLineSpacing(0f, 0.85f)

        btnLangToggle.transformationMethod = null
        btnLangToggle.includeFontPadding = false
        btnLangToggle.setLineSpacing(0f, 0.9f)
        btnLangToggle.setOnTouchListener(null)

        btnSpaceSwipe.transformationMethod = null
        btnSpaceSwipe.includeFontPadding = false
        btnSpaceSwipe.setLineSpacing(0f, 0.9f)

        val isLand = isPhoneLandscapeMode()

        if (::btnFullEnter.isInitialized) {
            val showFullEnter = currentMode == KeyboardMode.ZHUYIN_FULL || (!isLand && currentMode == KeyboardMode.ENGLISH_QWERTY)
            btnFullEnter.visibility = if (showFullEnter) View.VISIBLE else View.GONE
            if (showFullEnter) {
                applyEnterKeyLabel(btnFullEnter, isLand)
            }
        }
        val defaultBtnTextSize = if (isLand) 13.5f else 16f
        val langBtnTextSize = if (isLand) 11.5f else 14f

        btnMode123.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, defaultBtnTextSize)
        btnLangToggle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, langBtnTextSize)
        if (::btnComma.isInitialized) btnComma.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, defaultBtnTextSize)
        if (::btnPeriod.isInitialized) btnPeriod.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, defaultBtnTextSize)
        if (::btnFullEnter.isInitialized) btnFullEnter.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (isLand) 15f else 18f)

        // 分離式鍵盤時，底欄中央空隙（在全注音與全英文橫向模式時展開）
        val isFullKeyboard = currentMode == KeyboardMode.ZHUYIN_FULL || currentMode == KeyboardMode.ENGLISH_QWERTY
        if (::spacerBottomBar.isInitialized) {
            spacerBottomBar.visibility = if (isLand && isFullKeyboard) View.VISIBLE else View.GONE
        }

        when (currentMode) {
            KeyboardMode.ZHUYIN -> {
                layout12Key.visibility = View.VISIBLE
                if (::layoutZhuyinFull.isInitialized) layoutZhuyinFull.visibility = View.GONE
                layoutQwerty.visibility = View.GONE
                if (::layoutHandwriting.isInitialized) layoutHandwriting.visibility = View.GONE

                btnMode123.text = formatMode123Label("123")
                applyLangToggleLabel("全鍵", isLand)
                btnSpaceSwipe.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (isLand) 13f else 15f)
                btnSpaceSwipe.text = formatSpaceChineseSubModeLabel("中文", isCompact = false)
                btnQwertyToggle.visibility = View.GONE
                if (::btnComma.isInitialized) {
                    btnComma.visibility = View.VISIBLE
                    btnComma.text = if (isTraditionalMode()) "，" else ","
                }
                if (::btnPeriod.isInitialized) {
                    btnPeriod.visibility = View.VISIBLE
                    btnPeriod.text = if (isTraditionalMode()) "。" else "."
                }

                update12KeyLabelsZhuyin()
                if (::btnSymAt.isInitialized) {
                    applyEnterKeyLabel(btnSymAt, isLand)
                    btnSymAt.visibility = View.VISIBLE
                }
                btnClear?.text = "清空"
            }
            KeyboardMode.ZHUYIN_FULL -> {
                checkAndApplyFullKeyboardLayout()
                layout12Key.visibility = View.GONE
                if (::layoutZhuyinFull.isInitialized) layoutZhuyinFull.visibility = View.VISIBLE
                layoutQwerty.visibility = View.GONE
                if (::layoutHandwriting.isInitialized) layoutHandwriting.visibility = View.GONE

                val layoutStyle = PreferencesRepository.getFullKeyboardLayoutStyle(this)
                val isGboardStyle = (layoutStyle == PreferencesRepository.STYLE_GBOARD)

                btnMode123.text = formatMode123Label("?123")
                applyLangToggleLabel("9鍵", isLand)
                btnSpaceSwipe.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (isLand) 12f else 14f)
                btnSpaceSwipe.text = formatSpaceChineseSubModeLabel("注音", isCompact = true)
                btnQwertyToggle.visibility = View.GONE
                val showPunc = PreferencesRepository.isShowBottomPunctuation(this)
                if (::btnComma.isInitialized) {
                    btnComma.visibility = if (showPunc) View.VISIBLE else View.GONE
                    btnComma.text = if (isTraditionalMode()) "，" else ","
                }
                if (::btnPeriod.isInitialized) {
                    btnPeriod.visibility = if (!isGboardStyle && showPunc) View.VISIBLE else View.GONE
                    btnPeriod.text = if (isTraditionalMode()) "。" else "."
                }
                if (::btnFullEr.isInitialized) {
                    btnFullEr.visibility = if (isGboardStyle) View.VISIBLE else View.GONE
                }
                if (::btnFullBackspace.isInitialized) {
                    btnFullBackspace.visibility = if (isGboardStyle) View.VISIBLE else View.GONE
                }
                if (::btnFullEnter.isInitialized) {
                    btnFullEnter.visibility = View.VISIBLE
                    applyEnterKeyLabel(btnFullEnter, isLand)
                }
            }
            KeyboardMode.NUMBER_SYM -> {
                layout12Key.visibility = View.VISIBLE
                if (::layoutZhuyinFull.isInitialized) layoutZhuyinFull.visibility = View.GONE
                layoutQwerty.visibility = View.GONE
                if (::layoutHandwriting.isInitialized) layoutHandwriting.visibility = View.GONE

                val chineseLabel = if (lastChineseMode == KeyboardMode.ZHUYIN_FULL) "全鍵" else "注音"
                btnMode123.text = formatMode123Label(chineseLabel)
                applyLangToggleLabel("英文", isLand)
                btnSpaceSwipe.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (isLand) 13f else 15f)
                val spaceText = "空格"
                val spaceSpannable = SpannableString(spaceText).apply {
                    setSpan(StyleSpan(Typeface.BOLD), 0, spaceText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(ContextCompat.getColor(this@ZhuyinInputMethodService, R.color.kb_text_primary)), 0, spaceText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                btnSpaceSwipe.text = spaceSpannable
                btnQwertyToggle.visibility = View.VISIBLE
                btnQwertyToggle.text = "( )"
                if (::btnComma.isInitialized) {
                    btnComma.visibility = View.VISIBLE
                    btnComma.text = ","
                }
                if (::btnPeriod.isInitialized) {
                    btnPeriod.visibility = View.VISIBLE
                    btnPeriod.text = "%"
                }

                update12KeyLabelsNumbers()
                if (::btnSymAt.isInitialized) {
                    applyEnterKeyLabel(btnSymAt, isLand)
                    btnSymAt.visibility = View.VISIBLE
                }
                btnClear?.text = "@"
            }
            KeyboardMode.ENGLISH_QWERTY -> {
                layout12Key.visibility = View.GONE
                if (::layoutZhuyinFull.isInitialized) layoutZhuyinFull.visibility = View.GONE
                layoutQwerty.visibility = View.VISIBLE
                if (::layoutHandwriting.isInitialized) layoutHandwriting.visibility = View.GONE

                val currentTheme = ThemeManager.getCurrentTheme(this)
                ThemeManager.applyTheme(layoutQwerty, currentTheme)

                btnMode123.text = formatMode123Label("123")
                btnLangToggle.text = formatAbbrevLabel()
                btnSpaceSwipe.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (isLand) 12f else 14f)
                btnSpaceSwipe.text = formatSpaceChineseSubModeLabel("English", isCompact = !isLand)
                btnQwertyToggle.visibility = View.GONE
                if (::btnComma.isInitialized) {
                    btnComma.visibility = View.VISIBLE
                    btnComma.text = ","
                }
                if (::btnPeriod.isInitialized) {
                    btnPeriod.visibility = View.VISIBLE
                    btnPeriod.text = "."
                }

                updateQwertyKeysText()
                if (::btnSymAt.isInitialized) {
                    btnSymAt.text = "@"
                    btnSymAt.contentDescription = "@"
                    btnSymAt.visibility = View.VISIBLE
                }
                btnClear?.text = "清空"
            }
            KeyboardMode.HANDWRITING -> {
                ensureHandwritingRecognizer()
                layout12Key.visibility = View.GONE
                if (::layoutZhuyinFull.isInitialized) layoutZhuyinFull.visibility = View.GONE
                layoutQwerty.visibility = View.GONE
                if (::layoutHandwriting.isInitialized) layoutHandwriting.visibility = View.VISIBLE

                btnMode123.text = formatMode123Label("123")
                btnLangToggle.text = "⌫"
                btnLangToggle.setOnTouchListener { v, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            v.isPressed = true
                            triggerHapticFeedback()
                            performBackspace()
                            isRepeatingBackspace = true
                            repeatHandler.postDelayed(backspaceRunnable, INITIAL_REPEAT_DELAY)
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            v.isPressed = false
                            isRepeatingBackspace = false
                            repeatHandler.removeCallbacks(backspaceRunnable)
                            true
                        }
                        else -> false
                    }
                }
                btnSpaceSwipe.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (isLand) 12f else 14f)
                btnSpaceSwipe.text = formatSpaceChineseSubModeLabel("手寫", isCompact = false)
                btnQwertyToggle.visibility = View.GONE
                if (::btnSymAt.isInitialized) {
                    applyEnterKeyLabel(btnSymAt, isLand)
                    btnSymAt.visibility = View.VISIBLE
                }
                btnClear?.text = "清空"
            }
        }
        updateSymbolsDisplay()
        updateBottomBarOrder()
        applyFloatingLayout()
    }

    private fun applyEnterKeyLabel(btn: Button, isLand: Boolean) {
        val colors = ThemeManager.getThemeColors(this, ThemeManager.getCurrentTheme(this))
        btn.transformationMethod = null
        btn.includeFontPadding = false
        btn.setLineSpacing(0f, 0.9f)
        btn.text = KeyLabelHelper.formatEnterLabel(this, colors, isLandscape = isLand, iconDp = if (isLand) 11f else 12f)
        btn.contentDescription = "換行，長按搜尋"
    }

    private fun applyLangToggleLabel(tapAction: String, isLand: Boolean) {
        val colors = ThemeManager.getThemeColors(this, ThemeManager.getCurrentTheme(this))
        btnLangToggle.text = KeyLabelHelper.formatLangToggleLabel(tapAction, isSimplified, colors, isLandscape = isLand)
        btnLangToggle.contentDescription = "切換為$tapAction，長按切換繁簡（目前${if (isSimplified) "簡體" else "繁體"}）"
    }

    private fun updateBottomBarOrder() {
        if (!::layoutBottomBar.isInitialized || !::btnPeriod.isInitialized || !::btnSpaceSwipe.isInitialized) return
        val isZhuyinFull = currentMode == KeyboardMode.ZHUYIN_FULL
        val isEnglish = currentMode == KeyboardMode.ENGLISH_QWERTY
        val layoutStyle = PreferencesRepository.getFullKeyboardLayoutStyle(this)
        val isGboardStyle = (layoutStyle == PreferencesRepository.STYLE_GBOARD)

        if (::btnLangToggle.isInitialized && ::btnMode123.isInitialized && ::btnFullEnter.isInitialized) {
            if (isZhuyinFull && isGboardStyle) {
                // Gboard 注音全鍵盤排版 (100% 比照使用者截圖)：
                // [?123] [，] [9鍵·繁] [   注音 (空白 Space)   ] [ ㄦ ] [ ⌫ ] [ ↵ ]
                if (::btnFullEr.isInitialized) btnFullEr.visibility = View.VISIBLE
                if (::btnFullBackspace.isInitialized) btnFullBackspace.visibility = View.VISIBLE
                btnFullEnter.visibility = View.VISIBLE

                // 1) 確保 btnComma 排在 btnMode123 後方 (左側)
                val m123Idx = layoutBottomBar.indexOfChild(btnMode123)
                if (::btnComma.isInitialized) {
                    val commaIdx = layoutBottomBar.indexOfChild(btnComma)
                    if (m123Idx != -1 && commaIdx != m123Idx + 1) {
                        layoutBottomBar.removeView(btnComma)
                        val newM123Idx = layoutBottomBar.indexOfChild(btnMode123)
                        layoutBottomBar.addView(btnComma, newM123Idx + 1)
                    }
                }

                // 2) 確保 btnLangToggle 排在 btnComma (或 btnMode123) 後方 (左側)
                val anchor = if (::btnComma.isInitialized && btnComma.visibility == View.VISIBLE) btnComma else btnMode123
                val anchorIdx = layoutBottomBar.indexOfChild(anchor)
                val langIdx = layoutBottomBar.indexOfChild(btnLangToggle)
                if (anchorIdx != -1 && langIdx != anchorIdx + 1) {
                    layoutBottomBar.removeView(btnLangToggle)
                    val newAnchorIdx = layoutBottomBar.indexOfChild(anchor)
                    layoutBottomBar.addView(btnLangToggle, newAnchorIdx + 1)
                }

                // 3) 確保右側三顆鍵按順序排列在最後：btnFullEr -> btnFullBackspace -> btnFullEnter
                if (::btnFullEr.isInitialized) {
                    layoutBottomBar.removeView(btnFullEr)
                    layoutBottomBar.addView(btnFullEr)
                    (btnFullEr.layoutParams as? LinearLayout.LayoutParams)?.let {
                        it.weight = 1.0f
                        btnFullEr.layoutParams = it
                    }
                }
                if (::btnFullBackspace.isInitialized) {
                    layoutBottomBar.removeView(btnFullBackspace)
                    layoutBottomBar.addView(btnFullBackspace)
                    (btnFullBackspace.layoutParams as? LinearLayout.LayoutParams)?.let {
                        it.weight = 1.15f
                        btnFullBackspace.layoutParams = it
                    }
                }
                layoutBottomBar.removeView(btnFullEnter)
                layoutBottomBar.addView(btnFullEnter)
                (btnFullEnter.layoutParams as? LinearLayout.LayoutParams)?.let {
                    it.weight = 1.25f
                    btnFullEnter.layoutParams = it
                }

            } else if (isZhuyinFull || isEnglish) {
                // PC 大千全鍵盤或英文全鍵盤
                if (::btnFullEr.isInitialized) btnFullEr.visibility = View.GONE
                if (::btnFullBackspace.isInitialized) btnFullBackspace.visibility = View.GONE
                btnFullEnter.visibility = View.VISIBLE

                val m123Idx = layoutBottomBar.indexOfChild(btnMode123)
                val langIdx = layoutBottomBar.indexOfChild(btnLangToggle)
                if (m123Idx != -1 && langIdx != m123Idx + 1) {
                    layoutBottomBar.removeView(btnLangToggle)
                    val newM123Idx = layoutBottomBar.indexOfChild(btnMode123)
                    layoutBottomBar.addView(btnLangToggle, newM123Idx + 1)
                }

                layoutBottomBar.removeView(btnFullEnter)
                layoutBottomBar.addView(btnFullEnter)
                (btnFullEnter.layoutParams as? LinearLayout.LayoutParams)?.let {
                    it.weight = 1.4f
                    btnFullEnter.layoutParams = it
                }
            } else {
                // 9 鍵模式 / 數字模式 / 手寫模式：
                // [123] [，] [空白] [。] [切換鍵]
                if (::btnFullEr.isInitialized) btnFullEr.visibility = View.GONE
                if (::btnFullBackspace.isInitialized) btnFullBackspace.visibility = View.GONE
                btnFullEnter.visibility = View.GONE

                // 切換鍵移回最右側
                layoutBottomBar.removeView(btnLangToggle)
                layoutBottomBar.addView(btnLangToggle)
                (btnLangToggle.layoutParams as? LinearLayout.LayoutParams)?.let {
                    it.weight = 1.0f
                    btnLangToggle.layoutParams = it
                }

                // 調整句號與空白鍵順序
                val periodIndex = layoutBottomBar.indexOfChild(btnPeriod)
                val spaceIndex = layoutBottomBar.indexOfChild(btnSpaceSwipe)
                if (periodIndex != -1 && spaceIndex != -1 && periodIndex < spaceIndex) {
                    layoutBottomBar.removeView(btnPeriod)
                    val newSpaceIndex = layoutBottomBar.indexOfChild(btnSpaceSwipe)
                    val insertIndex = if (::spacerBottomBar.isInitialized && layoutBottomBar.indexOfChild(spacerBottomBar) > newSpaceIndex) {
                        layoutBottomBar.indexOfChild(spacerBottomBar) + 1
                    } else {
                        newSpaceIndex + 1
                    }
                    layoutBottomBar.addView(btnPeriod, insertIndex)
                }
            }
        }
    }

    private fun updateSymbolsDisplay() {
        if (::btnComma.isInitialized) {
            btnComma.text = if (currentMode == KeyboardMode.NUMBER_SYM) "," else if (isTraditionalMode()) "，" else ","
        }
        if (::btnPeriod.isInitialized) {
            btnPeriod.text = if (currentMode == KeyboardMode.NUMBER_SYM) "%" else if (isTraditionalMode()) "。" else "."
        }

        if (!::btnSym1.isInitialized) return

        when (currentMode) {
            KeyboardMode.NUMBER_SYM -> {
                // 數字模式：左側直出「+ - * / =」
                setupSymbolButton(btnSym1, "+", listOf("±", "++"))
                setupSymbolButton(btnSym2, "-", listOf("_", "–", "—"))
                setupSymbolButton(btnSym3, "*", listOf("×", "•", "°"))
                setupSymbolButton(btnSym4, "/", listOf("÷", "\\", "|"))
                setupSymbolButton(btnSym5, "=", listOf("≠", "≈", "≤", "≥"))
            }
            KeyboardMode.ZHUYIN, KeyboardMode.ZHUYIN_FULL -> {
                // 注音模式：常用全形標點（繁體中文高頻頓號置頂）
                setupSymbolButton(btnSym1, "？", listOf("?", "¿"))
                setupSymbolButton(btnSym2, "！", listOf("!", "¡"))
                setupSymbolButton(btnSym3, "……", listOf("…", "—"))
                setupSymbolButton(btnSym4, "：", listOf("；", "『", "』"))
                setupSymbolButton(btnSym5, "、", listOf("～", "·", "《", "》"))
            }
            KeyboardMode.ENGLISH_QWERTY -> {
                // QWERTY 模式下 layout_12key 隱藏，但仍重設按鈕避免殘留
                setupSymbolButton(btnSym1, "？", listOf("?", "¿"))
                setupSymbolButton(btnSym2, "！", listOf("!", "¡"))
                setupSymbolButton(btnSym3, "……", listOf("…", "—"))
                setupSymbolButton(btnSym4, "：", listOf("；", "『", "』"))
                setupSymbolButton(btnSym5, "、", listOf("～", "·", "《", "》"))
            }
            KeyboardMode.HANDWRITING -> {
                // 手寫模式：與注音相同標點
                setupSymbolButton(btnSym1, "？", listOf("?", "¿"))
                setupSymbolButton(btnSym2, "！", listOf("!", "¡"))
                setupSymbolButton(btnSym3, "……", listOf("…", "—"))
                setupSymbolButton(btnSym4, "：", listOf("；", "『", "』"))
                setupSymbolButton(btnSym5, "、", listOf("～", "·", "《", "》"))
            }
        }
    }

    private fun setupSymbolButton(btn: Button, primary: String, related: List<String>) {
        btn.text = primary
        btn.setOnClickListener {
            triggerHapticFeedback()
            commitSymbol(primary)
        }
        if (related.isNotEmpty()) {
            btn.setOnLongClickListener {
                triggerHapticFeedback()
                val popup = android.widget.PopupMenu(this, btn)
                for ((index, item) in related.withIndex()) {
                    popup.menu.add(0, index, index, item)
                }
                popup.setOnMenuItemClickListener { menuItem ->
                    triggerHapticFeedback()
                    commitSymbol(related[menuItem.itemId])
                    true
                }
                popup.show()
                true
            }
        } else {
            btn.setOnLongClickListener(null)
        }
    }

    private fun update12KeyLabelsZhuyin() {
        set12KeyText(1, "ㄅ ㄉ ㄚ")
        set12KeyText(2, "ㄍ ㄐ ㄞ")
        set12KeyText(3, "ㄓ ㄗ ㄢ ㄦ")
        set12KeyText(4, "ㄆ ㄊ ㄛ")
        set12KeyText(5, "ㄎ ㄑ ㄟ")
        set12KeyText(6, "ㄔ ㄘ ㄣ ㄧ")
        set12KeyText(7, "ㄇ ㄋ ㄜ")
        set12KeyText(8, "ㄏ ㄒ ㄠ ㄡ")
        set12KeyText(9, "ㄕ ㄙ ㄤ ㄨ")
        set12KeyText(10, "ㄈ ㄌ ㄝ")
        set12KeyText(11, "ˇ ˋ ˊ ˙ ˉ")
        set12KeyText(12, "ㄖ ㄥ ㄩ")
    }


    private fun update12KeyLabelsNumbers() {
        // 純數字模式：僅顯示大號粗體數字與主符號，移除英文字母
        for (i in 1..12) {
            val numStr = getNumberChar(i)
            val spannable = SpannableString(numStr).apply {
                setSpan(RelativeSizeSpan(1.4f), 0, numStr.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.BOLD), 0, numStr.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(ContextCompat.getColor(this@ZhuyinInputMethodService, R.color.kb_text_primary)), 0, numStr.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            set12KeyText(i, spannable)
        }
    }


    private fun set12KeyText(keyNum: Int, text: CharSequence) {
        val root = layout12Key
        val viewId = when (keyNum) {
            1 -> R.id.key_k1; 2 -> R.id.key_k2; 3 -> R.id.key_k3
            4 -> R.id.key_k4; 5 -> R.id.key_k5; 6 -> R.id.key_k6
            7 -> R.id.key_k7; 8 -> R.id.key_k8; 9 -> R.id.key_k9
            10 -> R.id.key_k10; 11 -> R.id.key_k11; 12 -> R.id.key_k12
            else -> return
        }
        val btn = root.findViewById<SwipeKeyButton>(viewId) ?: return
        btn.transformationMethod = null
        btn.includeFontPadding = false
        btn.setLineSpacing(0f, 0.9f)
        btn.text = text
    }

    private fun getNumberChar(keyNum: Int): String {
        return when (keyNum) {
            1 -> "1"; 2 -> "2"; 3 -> "3"
            4 -> "4"; 5 -> "5"; 6 -> "6"
            7 -> "7"; 8 -> "8"; 9 -> "9"
            10 -> "#"; 11 -> "0"; 12 -> "."
            else -> ""
        }
    }


    private fun getSwipeZhuyin(keyId: Int, direction: SwipeKeyButton.Direction): Char? {
        return when (keyId) {
            1 -> when (direction) { SwipeKeyButton.Direction.LEFT -> 'ㄅ'; SwipeKeyButton.Direction.DOWN -> 'ㄉ'; SwipeKeyButton.Direction.RIGHT -> 'ㄚ'; else -> null }
            2 -> when (direction) { SwipeKeyButton.Direction.LEFT -> 'ㄍ'; SwipeKeyButton.Direction.DOWN -> 'ㄐ'; SwipeKeyButton.Direction.RIGHT -> 'ㄞ'; else -> null }
            3 -> when (direction) { SwipeKeyButton.Direction.LEFT -> 'ㄓ'; SwipeKeyButton.Direction.DOWN -> 'ㄗ'; SwipeKeyButton.Direction.RIGHT -> 'ㄢ'; SwipeKeyButton.Direction.UP -> 'ㄦ' }
            4 -> when (direction) { SwipeKeyButton.Direction.LEFT -> 'ㄆ'; SwipeKeyButton.Direction.DOWN -> 'ㄊ'; SwipeKeyButton.Direction.RIGHT -> 'ㄛ'; else -> null }
            5 -> when (direction) { SwipeKeyButton.Direction.LEFT -> 'ㄎ'; SwipeKeyButton.Direction.DOWN -> 'ㄑ'; SwipeKeyButton.Direction.RIGHT -> 'ㄟ'; else -> null }
            6 -> when (direction) { SwipeKeyButton.Direction.LEFT -> 'ㄔ'; SwipeKeyButton.Direction.DOWN -> 'ㄘ'; SwipeKeyButton.Direction.RIGHT -> 'ㄣ'; SwipeKeyButton.Direction.UP -> 'ㄧ' }
            7 -> when (direction) { SwipeKeyButton.Direction.LEFT -> 'ㄇ'; SwipeKeyButton.Direction.DOWN -> 'ㄋ'; SwipeKeyButton.Direction.RIGHT -> 'ㄜ'; else -> null }
            8 -> when (direction) { SwipeKeyButton.Direction.LEFT -> 'ㄏ'; SwipeKeyButton.Direction.DOWN -> 'ㄒ'; SwipeKeyButton.Direction.RIGHT -> 'ㄠ'; SwipeKeyButton.Direction.UP -> 'ㄡ' }
            9 -> when (direction) { SwipeKeyButton.Direction.LEFT -> 'ㄕ'; SwipeKeyButton.Direction.DOWN -> 'ㄙ'; SwipeKeyButton.Direction.RIGHT -> 'ㄤ'; SwipeKeyButton.Direction.UP -> 'ㄨ' }
            10 -> when (direction) { SwipeKeyButton.Direction.LEFT -> 'ㄈ'; SwipeKeyButton.Direction.DOWN -> 'ㄌ'; SwipeKeyButton.Direction.RIGHT -> 'ㄝ'; else -> null }
            11 -> when (direction) { SwipeKeyButton.Direction.LEFT -> 'ˇ'; SwipeKeyButton.Direction.DOWN -> 'ˋ'; SwipeKeyButton.Direction.RIGHT -> 'ˊ'; SwipeKeyButton.Direction.UP -> '˙' }
            12 -> when (direction) { SwipeKeyButton.Direction.LEFT -> 'ㄖ'; SwipeKeyButton.Direction.DOWN -> 'ㄥ'; SwipeKeyButton.Direction.RIGHT -> 'ㄩ'; else -> null }
            else -> null
        }
    }

    private fun performBackspace() {
        triggerHapticFeedback(if (isRepeatingBackspace) HapticType.REPEAT_DELETE else HapticType.DELETE)
        lastUserTypingTime = SystemClock.uptimeMillis()
        dismissHomophonePopup()
        if (isHomophoneSelectionMode) {
            exitHomophoneSelectionMode()
            return
        }
        if (customComposingWord != null) {
            customComposingWord = null
            replacedCharsMap.clear()
        }
        if (currentMode == KeyboardMode.ZHUYIN_FULL && fullZhuyinBuffer.isNotEmpty()) {
            fullZhuyinBuffer.deleteCharAt(fullZhuyinBuffer.length - 1)
            if (fullZhuyinBuffer.isEmpty()) {
                if (!shouldBypassInlineComposing()) {
                    currentInputConnection?.finishComposingText()
                }
                clearCandidateBar()
            } else {
                updateComposingPreviewFull()
                val candidates = engine.searchFullZhuyin(fullZhuyinBuffer.toString())
                refreshUI(candidates)
            }
            return
        }
        if (engine.hasComposing()) {
            val candidates = engine.backspace()
            if (!engine.hasComposing()) {
                clearCandidateBar()
                updateComposingPreview()
                updateLeftZhuyinCombos()
            } else {
                refreshUI(candidates)
                if (currentMode == KeyboardMode.ZHUYIN) scheduleSlipCorrection()
            }
        } else {
            val ic = currentInputConnection
            if (ic != null) {
                try {
                    val selectedText = ic.getSelectedText(0)
                    if (!selectedText.isNullOrEmpty()) {
                        // 若有反白選取文字，直接以空字串替換以刪除選取範圍
                        ic.commitText("", 1)
                    } else {
                        // 針對已確認上屏文字退格刪除：
                        // 1. Android N (7.0+) 優先使用 deleteSurroundingTextInCodePoints 刪除完整字元 (含 Emoji / 延伸字符)
                        // 2. 其次使用 deleteSurroundingText 刪除一個字元
                        // 3. 備用容錯：若上述 API 失敗則調用系統軟鍵盤退格鍵事件
                        var deleted = false
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            deleted = ic.deleteSurroundingTextInCodePoints(1, 0)
                        }
                        if (!deleted) {
                            deleted = ic.deleteSurroundingText(1, 0)
                        }
                        if (!deleted) {
                            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                        }
                    }
                } catch (e: Exception) {
                    sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                }
            }
            // 剛上屏就退格刪掉 = 誤點或改主意，撤銷那一次的學習（詞頻與詞對）
            if (ignoreRevokeBackspaces > 0) {
                ignoreRevokeBackspaces--
            } else if (engine.revokeRecentLearning()) {
                ignoreRevokeBackspaces = (engine.lastRevokedTextLength - 1).coerceAtLeast(0)
            }
            // 退格後清除接續預測（因為前一個詞可能已被修改）
            lastCommittedWord = null
            clearCandidateBar()
        }
    }

    private fun cancelComposing() {
        dismissHomophonePopup()
        if (isHomophoneSelectionMode) {
            exitHomophoneSelectionMode()
        }
        isPhysicalSelecting = false
        if (isCandidateGridOpen) {
            closeCandidateGrid()
        }
        customComposingWord = null
        replacedCharsMap.clear()
        fullZhuyinBuffer.clear()
        composingSentence.clear()
        composingSyllables.clear()
        pinnedSentenceChars.clear()
        sentenceCursor = 0
        isSentenceSelecting = false
        physicalCandidatePageIndex = 0
        isSymbolLeadMode = false
        engine.clear()
        currentInputConnection?.finishComposingText()
        clearCandidateBar()
    }

    private fun isComposing(): Boolean =
        (currentMode == KeyboardMode.ZHUYIN_FULL && fullZhuyinBuffer.isNotEmpty()) || engine.hasComposing()

    /** 九鍵目前要送出的首選（含逐字替換過的詞、只涵蓋前幾鍵的部分上屏） */
    private fun topT9Commit() = ComposingCommit.topForT9(
        engine.getCandidates(), customComposingWord, engine.getKeyOnlyPreview(), engine.cleanKeyCount()
    )

    /**
     * 空白、Enter、標點共用：送出首選（接受預設）。沒有組字時什麼都不做，回傳 false。
     * 全鍵盤的上下文沿用最後一次按鍵時的那個（engine.currentContextWord），所以送出的就是畫面上的第一名。
     */
    private fun commitTopCandidate(): Boolean {
        if (!isComposing()) return false
        val top = if (currentMode == KeyboardMode.ZHUYIN_FULL && fullZhuyinBuffer.isNotEmpty()) {
            ComposingCommit.topForFull(engine.searchFullZhuyin(fullZhuyinBuffer.toString()).firstOrNull(), fullZhuyinBuffer.toString())
        } else {
            topT9Commit()
        }
        if (top.partial != null) commitPartialWord(top.partial)
        else commitProcessedWordWithUserDict(top.word, top.zhuyin, learn = top.learn, explicitPick = false)
        return true
    }

    /** 把組字中的內容全部送出（首選），之後才能接標點或執行搜尋 */
    private fun flushComposing() {
        if (composingSentence.isNotEmpty() || (isHardwareKeyboardConnected && fullZhuyinBuffer.isNotEmpty())) handlePhysicalEnter()
        ComposingCommit.flush({ isComposing() }, { commitTopCandidate() })
    }

    private fun commitSymbol(text: String) {
        flushComposing()
        // 之後的退格刪的是標點，不可回滾前一個詞的學習
        engine.learnBarrier()
        ignoreRevokeBackspaces = 0
        customComposingWord = null
        replacedCharsMap.clear()
        isHomophoneSelectionMode = false
        homophoneCharIndex = -1
        currentInputConnection?.commitText(text, 1)
        currentInputConnection?.finishComposingText()
        lastCommittedWord = null
        showNextWordPredictions("")
    }

    private fun safeCommitText(text: String): Boolean {
        val ic = currentInputConnection
        if (ic == null) {
            android.util.Log.w("BopomofoIME", "safeCommitText 失敗：InputConnection 為 null")
            return false
        }
        val result = ic.commitText(text, 1)
        ic.finishComposingText()
        return result
    }

    private fun commitTextDirectly(text: String) {
        engine.learnBarrier()
        ignoreRevokeBackspaces = 0
        customComposingWord = null
        replacedCharsMap.clear()
        isHomophoneSelectionMode = false
        homophoneCharIndex = -1
        safeCommitText(text)
        lastCommittedWord = null
        showNextWordPredictions("")
    }

    private fun commitProcessedText(text: String) {
        val finalText = if (isSimplified) ChineseConverter.toSimplified(text) else text
        safeCommitText(finalText)
    }


    private fun refreshUI(candidates: List<DictEntry>) {
        if (!::candidateContainer.isInitialized) return
        updateComposingPreview()
        updateCandidateBar(candidates)
        updateLeftZhuyinCombos()
        updateZhuyinFullPreview()
    }

    private fun updateZhuyinFullPreview() {
        val previewText = when {
            // 實體鍵盤或長句組字模式
            composingSentence.isNotEmpty() || (isHardwareKeyboardConnected && fullZhuyinBuffer.isNotEmpty()) -> {
                val sb = StringBuilder()
                val cursor = sentenceCursor.coerceIn(0, composingSentence.length)
                sb.append(composingSentence.substring(0, cursor))
                if (fullZhuyinBuffer.isNotEmpty()) {
                    sb.append(fullZhuyinBuffer)
                }
                sb.append(composingSentence.substring(cursor))
                sb.toString()
            }
            // 全鍵盤模式 (軟鍵盤大千注音)
            currentMode == KeyboardMode.ZHUYIN_FULL -> fullZhuyinBuffer.toString()
            // 九鍵模式 (T9 注音)：嚴格呈現純真實按鍵 (getKeyOnlyPreview)，符號數恆等於按鍵數，絕不把候選列的預測詞注音當作輸入狀態
            currentMode == KeyboardMode.ZHUYIN -> {
                if (customComposingWord != null) {
                    customComposingWord!!
                } else if (engine.hasComposing()) {
                    engine.getKeyOnlyPreview()
                } else {
                    ""
                }
            }
            else -> {
                if (fullZhuyinBuffer.isNotEmpty()) fullZhuyinBuffer.toString() else ""
            }
        }
        if (previewText.isNotEmpty()) {
            val currentTheme = ThemeManager.getCurrentTheme(this)
            val themeColors = ThemeManager.getThemeColors(this, currentTheme)
            val radiusPx = 14f * resources.displayMetrics.density
            tvZhuyinFullPreview?.background = ThemeManager.createKeyDrawable(themeColors.actionKeyBg, themeColors.keyPressed, themeColors.stroke, radiusPx)
            tvZhuyinFullPreview?.setTextColor(themeColors.textPrimary)
            tvZhuyinFullPreview?.text = previewText
            layoutZhuyinPreview?.visibility = View.VISIBLE
        } else {
            tvZhuyinFullPreview?.text = ""
            layoutZhuyinPreview?.visibility = View.GONE
        }
    }

    private fun updateComposingPreview() {
        if (currentMode == KeyboardMode.ZHUYIN_FULL) {
            updateComposingPreviewFull()
            return
        }
        if (!engine.hasComposing()) {
            if (!shouldBypassInlineComposing()) {
                currentInputConnection?.setComposingText("", 1)
                currentInputConnection?.finishComposingText()
            }
            customComposingWord = null
            replacedCharsMap.clear()
            isHomophoneSelectionMode = false
            homophoneCharIndex = -1
            lastComposingStart = -1
            lastComposingEnd = -1
            return
        }
        if (shouldBypassInlineComposing()) {
            return
        }
        val custom = customComposingWord
        if (custom == null && currentMode == KeyboardMode.ZHUYIN) {
            // 九鍵：上方輸入狀態只顯示「真實按下的鍵」，預測詞只出現在候選列，絕不寫進輸入狀態
            currentInputConnection?.setComposingText(engine.getKeyOnlyPreview(), 1)
            return
        }
        val previewWord = custom ?: engine.getTopComposingWord()
        val finalPreview = if (isSimplified) ChineseConverter.toSimplified(previewWord) else previewWord
        currentInputConnection?.setComposingText(finalPreview, 1)
    }

    /**
     * 九鍵四向滑動輸入單一注音符號：獨立上屏，不碰目前的組字。
     * 組字中時先暫時清掉輸入框的 composing（否則 commitText 會把它整段取代掉），
     * 上屏符號後再依真實按鍵還原 composing，符號會落在組字文字之前。
     */
    private fun commitSwipeSymbol(symbol: String) {
        customComposingWord = null
        replacedCharsMap.clear()
        isHomophoneSelectionMode = false
        homophoneCharIndex = -1
        if (!engine.hasComposing()) {
            commitTextDirectly(symbol)
            return
        }
        val ic = currentInputConnection ?: return
        ic.beginBatchEdit()
        try {
            ic.setComposingText("", 1)
            ic.commitText(symbol, 1)
            updateComposingPreview()
        } finally {
            ic.endBatchEdit()
        }
        lastCommittedWord = null
    }

    private fun updateLeftZhuyinCombos() {
        if (!::containerZhuyinCombos.isInitialized || !::layoutSymbols.isInitialized || !::scrollZhuyinCombos.isInitialized) return
        if (!engine.hasComposing() || currentMode != KeyboardMode.ZHUYIN) {
            layoutSymbols.visibility = View.VISIBLE
            scrollZhuyinCombos.visibility = View.GONE
            for (btn in comboButtonPool) {
                btn.visibility = View.GONE
            }
            return
        }

        layoutSymbols.visibility = View.GONE
        scrollZhuyinCombos.visibility = View.VISIBLE

        val combos = engine.getPossibleZhuyinCombinations()
        val density = resources.displayMetrics.density
        val count = combos.size
        val targetHeightDp = when {
            count >= 6 -> 36
            count >= 4 -> 40
            count >= 3 -> 44
            else -> 48
        }
        val btnHeightPx = (targetHeightDp * density).toInt()

        val currentTheme = ThemeManager.getCurrentTheme(this)
        val themeColors = ThemeManager.getThemeColors(this, currentTheme)
        val radiusPx = 6f * density
        val boldTf = FontCache.getBopomofoBoldTypeface(this) ?: android.graphics.Typeface.defaultFromStyle(android.graphics.Typeface.BOLD)

        for (i in 0 until count) {
            val combo = combos[i]
            val btn = if (i < comboButtonPool.size) {
                val existing = comboButtonPool[i]
                if (existing.parent != containerZhuyinCombos) {
                    (existing.parent as? ViewGroup)?.removeView(existing)
                    containerZhuyinCombos.addView(existing)
                }
                existing
            } else {
                Button(this).apply {
                    gravity = Gravity.CENTER
                    isAllCaps = false
                    includeFontPadding = false
                    isSingleLine = true
                    containerZhuyinCombos.addView(this)
                    comboButtonPool.add(this)
                }
            }

            // 套用當前主題顏色與圓角邊框（徹底去除寫死橘色 #E65100，完全融合主題配色）
            btn.background = ThemeManager.createKeyDrawable(themeColors.actionKeyBg, themeColors.keyPressed, themeColors.stroke, radiusPx)
            btn.setTextColor(themeColors.accent)
            btn.typeface = boldTf

            // SwiftKey 單字音節模型：字串短小精確，字級調大清晰好讀
            val dynamicTextSize = when {
                combo.length >= 4 -> 13.5f
                combo.length == 3 -> 15.0f
                combo.length == 2 -> 16.5f
                else -> 17.5f
            }
            btn.textSize = dynamicTextSize
            btn.setPadding(2, 0, 2, 0)

            val params = (btn.layoutParams as? LinearLayout.LayoutParams) ?: LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                btnHeightPx
            )
            params.height = btnHeightPx
            params.setMargins(2, 1, 2, 1)
            btn.layoutParams = params

            btn.text = combo
            btn.setOnClickListener {
                triggerHapticFeedback(HapticType.KEY_PRESS)
                val filtered = engine.confirmStepSyllable(combo)
                refreshUI(filtered)
            }
            btn.visibility = View.VISIBLE
        }

        for (i in count until comboButtonPool.size) {
            comboButtonPool[i].visibility = View.GONE
        }
    }

    private fun clearCandidateBar() {
        layoutZhuyinPreview?.visibility = View.GONE
        tvZhuyinFullPreview?.text = ""
        for (tv in candidateTextViewPool) {
            tv.visibility = View.GONE
        }
        candidateMoreIndicator?.visibility = View.GONE
        btnCandidateExpand?.visibility = View.GONE
        candidateScroll?.scrollTo(0, 0)
        currentCandidateList = emptyList()
        if (isCandidateGridOpen) {
            closeCandidateGrid()
        }
    }

    private fun openCandidateGrid() {
        if (isHardwareKeyboardConnected) return // 實體鍵盤不開啟觸控大面板，全由 48dp 迷你候選列操作
        if (currentCandidateList.isEmpty()) return
        triggerHapticFeedback(HapticType.MODE_SWITCH)
        isCandidateGridOpen = true

        layout12Key.visibility = View.GONE
        layoutQwerty.visibility = View.GONE
        if (::layoutHandwriting.isInitialized) layoutHandwriting.visibility = View.GONE
        if (::layoutZhuyinFull.isInitialized) layoutZhuyinFull.visibility = View.GONE
        if (::symbolPanelController.isInitialized) symbolPanelController.hide(notify = false)

        layoutCandidateGrid?.visibility = View.VISIBLE
        btnCandidateExpand?.text = "▲"
        enlargeCandidateGridArea()
        populateCandidateGrid()
        // 內容重建不會重設捲動位置，不歸零的話會停在上次翻到的地方
        scrollCandidateGrid?.scrollTo(0, 0)
        scrollCandidateGrid?.post { scrollCandidateGrid?.scrollTo(0, 0) }
    }

    /** 展開候選時收起底欄（123／逗號／中文空白／句號／全鍵），把它的高度再加上約 35% 都給候選面板；僅手機直向。 */
    private fun enlargeCandidateGridArea() {
        if (isPhoneLandscapeMode() || !::layoutMainFrame.isInitialized || !::layoutBottomBar.isInitialized) return
        if (gridSavedMainHeightPx != Int.MIN_VALUE) return
        val lp = layoutMainFrame.layoutParams ?: return
        val mainH = lp.height.takeIf { it > 0 } ?: layoutMainFrame.height
        if (mainH <= 0) return
        val bottomH = layoutBottomBar.height.takeIf { it > 0 } ?: layoutBottomBar.layoutParams.height.coerceAtLeast(0)
        gridSavedMainHeightPx = lp.height
        layoutBottomBar.visibility = View.GONE
        lp.height = mainH + bottomH + (mainH * 0.35f).toInt()
        layoutMainFrame.requestLayout()
    }

    private fun restoreCandidateGridArea() {
        if (gridSavedMainHeightPx == Int.MIN_VALUE) return
        if (::layoutMainFrame.isInitialized) {
            layoutMainFrame.layoutParams?.height = gridSavedMainHeightPx
            layoutMainFrame.requestLayout()
        }
        if (::layoutBottomBar.isInitialized && !isHardwareKeyboardConnected) layoutBottomBar.visibility = View.VISIBLE
        gridSavedMainHeightPx = Int.MIN_VALUE
    }

    private fun closeCandidateGrid() {
        if (!isCandidateGridOpen) return
        isCandidateGridOpen = false
        layoutCandidateGrid?.visibility = View.GONE
        btnCandidateExpand?.text = "▼"
        restoreCandidateGridArea()
        if (isHardwareKeyboardConnected) {
            layoutMainFrame.visibility = View.GONE
        } else {
            updateKeyboardModeUI()
        }
    }

    private fun populateCandidateGrid() {
        val count = currentCandidateList.size
        tvCandidateGridTitle?.text = "全部候選字 (共 ${count} 個)"
        containerCandidateGrid?.removeAllViews()

        val currentTheme = ThemeManager.getCurrentTheme(this)
        val themeColors = ThemeManager.getThemeColors(this, currentTheme)
        layoutCandidateGrid?.setBackgroundColor(themeColors.bg)
        tvCandidateGridTitle?.setTextColor(themeColors.textSecondary)
        btnCandidateGridClose?.setTextColor(themeColors.accent)

        val itemsPerRow = 4
        val rows = currentCandidateList.chunked(itemsPerRow)

        for (rowItems in rows) {
            val rowLayout = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = 3
                    bottomMargin = 3
                }
                orientation = LinearLayout.HORIZONTAL
            }

            for (entry in rowItems) {
                val btn = Button(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    ).apply {
                        marginStart = 3
                        marginEnd = 3
                    }
                    val displayWord = if (isSimplified) ChineseConverter.toSimplified(entry.word) else entry.word
                    text = displayWord
                    textSize = 17f
                    setTextColor(themeColors.textPrimary)
                    setOnClickListener {
                        triggerHapticFeedback(HapticType.COMMIT)
                        closeCandidateGrid()
                        if (isSentenceSelecting && sentenceCursor < composingSentence.length) {
                            val chosenChar = entry.word[0].toString()
                            composingSentence.setCharAt(sentenceCursor, chosenChar[0])
                            pinnedSentenceChars[sentenceCursor] = chosenChar
                            if (sentenceCursor < composingSentence.length - 1) {
                                sentenceCursor++
                            } else {
                                sentenceCursor = composingSentence.length
                                isSentenceSelecting = false
                            }
                            updateComposingDisplay()
                        } else if (isHomophoneSelectionMode) {
                            applyHomophoneReplacement(entry)
                        } else {
                            selectCandidate(entry)
                        }
                    }
                }
                rowLayout.addView(btn)
            }

            if (rowItems.size < itemsPerRow) {
                for (j in 0 until (itemsPerRow - rowItems.size)) {
                    val spacer = View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                    }
                    rowLayout.addView(spacer)
                }
            }
            containerCandidateGrid?.addView(rowLayout)
        }
    }

    fun applyFloatingLayout() {
        val root = rootView ?: return

        val density = resources.displayMetrics.density
        val isLandscape = isPhoneLandscapeMode()
        val currentTheme = ThemeManager.getCurrentTheme(this)
        val themeColors = ThemeManager.getThemeColors(this, currentTheme)

        // 方案 A（Gboard 樣式橫向懸浮小鍵盤）：
        // 在手機橫向模式下，9 鍵模式（注音九宮格、數字符號九宮格）變為靠邊的緊湊懸浮小鍵盤（約 330dp）
        // 剩餘螢幕完全透明不遮擋內容，支援單手左右切換（預設靠右便於右手拇指單手輸入）
        val is9KeyMode = currentMode == KeyboardMode.ZHUYIN || currentMode == KeyboardMode.NUMBER_SYM
        if (isLandscape && is9KeyMode) {
            val screenWidthPx = resources.displayMetrics.widthPixels
            floatingWidthDp = PreferencesRepository.getFloatingWidthDp(this).coerceIn(240, (screenWidthPx / density).toInt())
            floatingHeightDp = PreferencesRepository.getFloatingHeightDp(this).coerceIn(80, 240)
            isFloatingDocked = PreferencesRepository.isFloatingDocked(this)

            if (isFloatingDocked) {
                // 收進邊緣狀態：鍵盤主體隱藏，僅邊緣留存浮標
                if (::layoutCandidateBar.isInitialized) layoutCandidateBar.visibility = View.GONE
                if (::layoutMainFrame.isInitialized) layoutMainFrame.visibility = View.GONE
                if (::layoutBottomBar.isInitialized) layoutBottomBar.visibility = View.GONE
                if (::layoutResizeHandle.isInitialized) layoutResizeHandle.visibility = View.GONE
                if (::layoutFloatingDragBar.isInitialized) layoutFloatingDragBar.visibility = View.GONE
                if (::layoutFloatingDockedHandle.isInitialized) {
                    layoutFloatingDockedHandle.visibility = View.VISIBLE
                }

                root.setPadding(8, 8, 8, 8)
                root.setBackgroundColor(Color.TRANSPARENT)
                root.translationX = 0f
                root.translationY = 0f
                return
            }

            // 展開懸浮鍵盤狀態
            if (::layoutCandidateBar.isInitialized) layoutCandidateBar.visibility = View.VISIBLE
            if (::layoutMainFrame.isInitialized) layoutMainFrame.visibility = View.VISIBLE
            if (::layoutBottomBar.isInitialized) layoutBottomBar.visibility = View.VISIBLE
            if (::layoutResizeHandle.isInitialized) layoutResizeHandle.visibility = View.GONE
            if (::layoutFloatingDragBar.isInitialized) layoutFloatingDragBar.visibility = View.VISIBLE
            if (::btnFloatingDock.isInitialized) btnFloatingDock.visibility = View.VISIBLE
            if (::layoutFloatingDockedHandle.isInitialized) layoutFloatingDockedHandle.visibility = View.GONE

            val targetWidthPx = (floatingWidthDp * density).toInt()
            val remainingPx = (screenWidthPx - targetWidthPx).coerceAtLeast(0)

            val leftPad = remainingPx
            val rightPad = 0

            root.setPadding(leftPad, 2, rightPad, 2)
            // 將多餘空間設為完全透明，僅小鍵盤本體帶有底色與圓角
            root.setBackgroundColor(Color.TRANSPARENT)

            // 恢復儲存的浮動偏移量並限制於螢幕有效範圍內
            val rawOffsetX = PreferencesRepository.getFloatingOffsetXDp(this) * density
            val rawOffsetY = PreferencesRepository.getFloatingOffsetYDp(this) * density

            val baseLeft = remainingPx.toFloat()
            val minTransX = -baseLeft
            val maxTransX = (screenWidthPx - targetWidthPx - baseLeft).toFloat()

            val screenHeightPx = resources.displayMetrics.heightPixels
            val kbContentHeight = getFloatingContentHeightPx(density)

            val loc = IntArray(2)
            root.getLocationInWindow(loc)
            val baseTopY = (loc[1] - root.translationY).coerceAtLeast(0f)
            val minTransY = -baseTopY
            val maxTransY = (screenHeightPx - baseTopY - kbContentHeight).coerceAtLeast(minTransY)

            floatingOffsetX = rawOffsetX.coerceIn(minTransX, maxTransX)
            floatingOffsetY = rawOffsetY.coerceIn(minTransY, maxTransY)
            root.translationX = floatingOffsetX
            root.translationY = floatingOffsetY

            if (::layoutCandidateBar.isInitialized) {
                val candidateBgDrawable = android.graphics.drawable.GradientDrawable().apply {
                    setColor(themeColors.candidateBg)
                    cornerRadii = floatArrayOf(
                        10f * density, 10f * density,
                        10f * density, 10f * density,
                        0f, 0f, 0f, 0f
                    )
                }
                layoutCandidateBar.background = candidateBgDrawable
            }
            if (::layoutMainFrame.isInitialized) {
                layoutMainFrame.setBackgroundColor(themeColors.bg)
            }
            if (::layoutBottomBar.isInitialized) {
                layoutBottomBar.setBackgroundColor(themeColors.bg)
            }
            if (::layoutFloatingDragBar.isInitialized) {
                val dragBgDrawable = android.graphics.drawable.GradientDrawable().apply {
                    setColor(themeColors.bg)
                    cornerRadii = floatArrayOf(
                        0f, 0f, 0f, 0f,
                        0f, 0f, 0f, 0f,
                        10f * density, 10f * density,
                        10f * density, 10f * density
                    )
                }
                layoutFloatingDragBar.background = dragBgDrawable
            }
            // 橫向 9 鍵懸浮模式：視窗擴展為全螢幕，突破邊界裁剪，可自由拉至螢幕頂部或底部
            window?.window?.let { win ->
                win.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                win.decorView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                win.setDimAmount(0f)
                win.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                win.navigationBarColor = android.graphics.Color.TRANSPARENT
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    win.isNavigationBarContrastEnforced = false
                }
                win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                win.setGravity(Gravity.TOP or Gravity.START)
                if (win.decorView is ViewGroup) {
                    (win.decorView as ViewGroup).clipChildren = false
                    (win.decorView as ViewGroup).clipToPadding = false
                }
            }
            // 核心關鍵：解除所有父級容器（parentPanel, mInputFrame, DecorView 等）的裁剪限制與尺寸限制
            // 避免小鍵盤向下拖曳超出原本預設高度時被父容器裁剪（彷彿被背景遮住）
            var p: android.view.ViewParent? = root.parent
            while (p != null) {
                if (p is ViewGroup) {
                    p.clipChildren = false
                    p.clipToPadding = false
                    val lp = p.layoutParams
                    if (lp != null && lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
                        lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                        p.layoutParams = lp
                    }
                }
                if (p is View) {
                    p.setBackgroundColor(Color.TRANSPARENT)
                }
                p = p.parent
            }
            return
        }

        // 非橫向 9 鍵模式：恢復原本的主題全幅背景與重設位移
        window?.window?.let { win ->
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.setGravity(Gravity.BOTTOM)
        }
        isFloatingDocked = false
        if (::layoutFloatingDockedHandle.isInitialized) layoutFloatingDockedHandle.visibility = View.GONE
        if (::btnFloatingDock.isInitialized) btnFloatingDock.visibility = View.GONE
        if (::layoutCandidateBar.isInitialized) layoutCandidateBar.visibility = View.VISIBLE
        if (::layoutMainFrame.isInitialized) layoutMainFrame.visibility = View.VISIBLE
        if (::layoutBottomBar.isInitialized) layoutBottomBar.visibility = View.VISIBLE
        if (::layoutResizeHandle.isInitialized) layoutResizeHandle.visibility = View.VISIBLE
        root.translationX = 0f
        root.translationY = 0f
        if (::layoutFloatingDragBar.isInitialized) {
            layoutFloatingDragBar.visibility = View.GONE
        }
        root.setBackgroundColor(themeColors.bg)
        if (::layoutCandidateBar.isInitialized) {
            layoutCandidateBar.setBackgroundColor(themeColors.candidateBg)
        }
        if (::layoutMainFrame.isInitialized) {
            layoutMainFrame.setBackgroundColor(Color.TRANSPARENT)
        }
        if (::layoutBottomBar.isInitialized) {
            layoutBottomBar.setBackgroundColor(Color.TRANSPARENT)
        }

        root.setPadding(4, 4, 4, 4)
    }

    /**
     * 動態取得當前候選字條的實際可用水平內容寬度（像素）
     * 支援直向、橫向、平板及分割視窗螢幕自適應
     */
    private fun getCandidateContentAvailableWidth(): Int {
        val scrollW = candidateScroll?.width ?: 0
        val totalW = if (scrollW > 0) {
            scrollW
        } else {
            val rootW = rootView?.width?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            val density = resources.displayMetrics.density
            val symbolBtnW = (42 * density).toInt()
            val sidePadding = (46 * density).toInt()
            (rootW - symbolBtnW - sidePadding).coerceAtLeast(200)
        }
        val containerPad = (candidateContainer.paddingStart) + (candidateContainer.paddingEnd)
        return (totalW - containerPad).coerceAtLeast(150)
    }

    /**
     * 依據螢幕可用寬度動態切分實體鍵盤候選字分頁
     * 確保每頁所有候選項目與分頁指示器 [X/Y ↓] 100% 完整顯示在螢幕可視區內，絕不被裁切
     */
    private fun partitionCandidatesForPhysicalMode(
        candidates: List<DictEntry>,
        contentWidth: Int
    ): List<List<DictEntry>> {
        if (candidates.isEmpty()) return emptyList()

        val measurePaint = Paint().apply {
            textSize = 20f * resources.displayMetrics.scaledDensity
            isAntiAlias = true
        }
        val itemPadding = (CANDIDATE_BAR_PADDING_PX * 2).toFloat()
        // 預估分頁指示標籤寬度 [99/99 ↓]
        val indicatorWidth = measurePaint.measureText("[99/99 ↓]") + itemPadding + 8f
        val maxAvailableWidth = contentWidth.toFloat()

        // 試算：如果全部候選字能在單頁（最多 MAX_PHYSICAL_PAGE_SIZE 個）全部塞下且不超過 contentWidth，不需要指示器
        if (candidates.size <= MAX_PHYSICAL_PAGE_SIZE) {
            var totalW = 0f
            var allFit = true
            for (idx in candidates.indices) {
                val rawWord = if (isSimplified) ChineseConverter.toSimplified(candidates[idx].word) else candidates[idx].word
                val w = measurePaint.measureText("${idx + 1}. $rawWord") + itemPadding
                totalW += w
                if (totalW > maxAvailableWidth) {
                    allFit = false
                    break
                }
            }
            if (allFit) {
                return listOf(candidates.take(MAX_PHYSICAL_PAGE_SIZE))
            }
        }

        // 多頁動態切分：每頁最多 MAX_PHYSICAL_PAGE_SIZE 字（嚴格限制 <= 9），且總寬度不超過 (contentWidth - indicatorWidth)
        val pages = mutableListOf<List<DictEntry>>()
        var curPage = mutableListOf<DictEntry>()
        var curWidth = 0f
        val maxLimitWithIndicator = (maxAvailableWidth - indicatorWidth).coerceAtLeast(100f)

        var i = 0
        while (i < candidates.size) {
            val entry = candidates[i]
            val rawWord = if (isSimplified) ChineseConverter.toSimplified(entry.word) else entry.word
            val itemNum = curPage.size + 1
            val itemWidth = measurePaint.measureText("$itemNum. $rawWord") + itemPadding

            if (curPage.isNotEmpty() && (curWidth + itemWidth > maxLimitWithIndicator || curPage.size >= MAX_PHYSICAL_PAGE_SIZE)) {
                pages.add(curPage.take(MAX_PHYSICAL_PAGE_SIZE))
                curPage = mutableListOf()
                curWidth = 0f
            } else {
                curPage.add(entry)
                curWidth += itemWidth
                i++
            }
        }
        if (curPage.isNotEmpty()) {
            pages.add(curPage.take(MAX_PHYSICAL_PAGE_SIZE))
        }
        return pages
    }

    private var candidateRenderGen = 0
    private var candidateTouchGen = 0
    private var candidateRenderUptime = 0L

    private fun updateCandidateBar(candidates: List<DictEntry>) {
        candidateRenderGen++
        candidateRenderUptime = SystemClock.uptimeMillis()
        if (!engine.hasComposing() && fullZhuyinBuffer.isEmpty() && composingSentence.isEmpty()) {
            layoutZhuyinPreview?.visibility = View.GONE
            tvZhuyinFullPreview?.text = ""
        }
        val effectiveCandidates = if (isSymbolLeadMode) {
            listOf(
                DictEntry("【全形標點模式】", "", 999_999_999),
                DictEntry("，(按 ,)", "", 999_999),
                DictEntry("。(按 .)", "", 999_998),
                DictEntry("？(按 /)", "", 999_997),
                DictEntry("！(按 1)", "", 999_996),
                DictEntry("；(按 ;)", "", 999_995),
                DictEntry("「 (按 [)", "", 999_994),
                DictEntry("」 (按 ])", "", 999_993),
                DictEntry("、(按 \\)", "", 999_992),
                DictEntry("～(按 `)", "", 999_991)
            )
        } else {
            candidates
        }
        currentCandidateList = effectiveCandidates

        // 實體鍵盤模式：徹底隱藏觸控版的展開按鈕，全由 48dp 迷你列自身的分頁與方向鍵完成
        btnCandidateExpand?.visibility = if (!isHardwareKeyboardConnected && effectiveCandidates.isNotEmpty()) View.VISIBLE else View.GONE
        if (isCandidateGridOpen && !isHardwareKeyboardConnected) {
            populateCandidateGrid()
        }

        // 實體鍵盤動態自適應螢幕寬度分頁，觸控模式則保持原本流動清單
        val displayCandidates: List<DictEntry>
        val isPhysicalMode = isHardwareKeyboardConnected
        var pageIndicatorText: String? = null

        if (isPhysicalMode && !isSymbolLeadMode) {
            val availableW = getCandidateContentAvailableWidth()
            physicalCandidatePages = partitionCandidatesForPhysicalMode(effectiveCandidates, availableW)
            val totalPages = physicalCandidatePages.size.coerceAtLeast(1)
            physicalCandidatePageIndex = physicalCandidatePageIndex.coerceIn(0, totalPages - 1)
            val pagedItems = physicalCandidatePages.getOrElse(physicalCandidatePageIndex) { emptyList() }
            if (totalPages > 1) {
                pageIndicatorText = "[${physicalCandidatePageIndex + 1}/$totalPages ↓]"
            }
            displayCandidates = pagedItems
        } else {
            physicalCandidatePages = emptyList()
            displayCandidates = effectiveCandidates.take(MAX_CANDIDATES_DISPLAY)
        }

        val count = displayCandidates.size
        val totalRenderCount = count + (if (pageIndicatorText != null) 1 else 0)

        for (i in 0 until totalRenderCount) {
            val isPageIndicator = (i == count && pageIndicatorText != null)
            val entry = if (!isPageIndicator) displayCandidates[i] else DictEntry(pageIndicatorText!!, "", 0)

            val isZhuyinHeader = isSymbolLeadMode && i == 0
            val rawWord = if (isSimplified && !isPageIndicator) ChineseConverter.toSimplified(entry.word) else entry.word
            val isSelectingState = isSentenceSelecting || isCandidateGridOpen || isHomophoneSelectionMode || isSymbolLeadMode
            val displayWord = if (isPhysicalMode && isSelectingState && !isZhuyinHeader && !isPageIndicator && !isSymbolLeadMode && i < 9) {
                "${i + 1}. $rawWord"
            } else {
                rawWord
            }

            val tv = if (i < candidateTextViewPool.size) {
                val existing = candidateTextViewPool[i]
                if (existing.parent != candidateContainer) {
                    (existing.parent as? ViewGroup)?.removeView(existing)
                    candidateContainer.addView(existing)
                }
                existing
            } else {
                TextView(this).apply {
                    textSize = 20f
                    setPadding(
                        CANDIDATE_BAR_PADDING_PX,
                        CANDIDATE_BAR_PADDING_VERTICAL_PX,
                        CANDIDATE_BAR_PADDING_PX,
                        CANDIDATE_BAR_PADDING_VERTICAL_PX
                    )
                    candidateContainer.addView(this)
                    candidateTextViewPool.add(this)
                }
            }

            val currentTheme = ThemeManager.getCurrentTheme(this)
            val themeColors = ThemeManager.getThemeColors(this, currentTheme)
            tv.text = if (entry.slipped) "~$displayWord" else displayWord

            if (isPageIndicator) {
                tv.setTextColor(themeColors.accent)
                tv.setTypeface(null, Typeface.BOLD)
                tv.setBackgroundResource(R.drawable.bg_key_action)
                tv.setOnClickListener {
                    triggerHapticFeedback(HapticType.MODE_SWITCH)
                    val totalPages = physicalCandidatePages.size
                    if (totalPages > 1) {
                        if (physicalCandidatePageIndex + 1 < totalPages) {
                            physicalCandidatePageIndex++
                        } else {
                            physicalCandidatePageIndex = 0
                        }
                        updateCandidateBar(currentCandidateList)
                    }
                }

            } else if (isZhuyinHeader) {
                tv.setTextColor(themeColors.accent)
                tv.setTypeface(null, Typeface.BOLD)
                tv.setBackgroundResource(R.drawable.bg_key_action)
                tv.setOnClickListener {
                    triggerHapticFeedback(HapticType.COMMIT)
                    if (isSymbolLeadMode) {
                        isSymbolLeadMode = false
                        updateComposingDisplay()
                    } else {
                        val zhuyinStr = fullZhuyinBuffer.toString()
                        fullZhuyinBuffer.clear()
                        currentInputConnection?.finishComposingText()
                        safeCommitText(zhuyinStr)
                        clearCandidateBar()
                    }
                }
                tv.setOnLongClickListener {
                    triggerHapticFeedback(HapticType.MODE_SWITCH)
                    fullZhuyinBuffer.clear()
                    currentInputConnection?.setComposingText("", 1)
                    currentInputConnection?.finishComposingText()
                    clearCandidateBar()
                    true
                }
            } else {
                val isFirstCandidate = (i == 0)
                tv.setTextColor(
                    if (isFirstCandidate) themeColors.candidateText
                    else themeColors.textPrimary
                )
                tv.setTypeface(null, Typeface.NORMAL)
                tv.background = null

                tv.setOnClickListener {
                    triggerHapticFeedback(HapticType.COMMIT)
                    if (isCandidateGridOpen) {
                        closeCandidateGrid()
                    }
                    if (isSymbolLeadMode) {
                        isSymbolLeadMode = false
                        val symbolText = entry.word.substringBefore("(")
                        handlePhysicalEnter()
                        commitTextDirectly(symbolText)
                        updateComposingDisplay()
                        return@setOnClickListener
                    }
                    // 實體鍵盤改字與選字模式點選
                    if (isSentenceSelecting) {
                        if (sentenceCursor < composingSentence.length) {
                            val chosenChar = entry.word[0].toString()
                            pinnedSentenceChars[sentenceCursor] = chosenChar
                            val nextCursor = if (sentenceCursor < composingSentence.length - 1) sentenceCursor + 1 else composingSentence.length
                            val stillSelecting = nextCursor < composingSentence.length
                            recalculateSentenceFromSyllables(skipUiUpdate = true)
                            sentenceCursor = nextCursor
                            isSentenceSelecting = stillSelecting
                            physicalCandidatePageIndex = 0
                            updateComposingDisplay()
                            return@setOnClickListener
                        } else {
                            composingSentence.clear()
                            composingSentence.append(entry.word)
                            pinnedSentenceChars.clear()
                            for (idx in entry.word.indices) {
                                pinnedSentenceChars[idx] = entry.word[idx].toString()
                            }
                            sentenceCursor = composingSentence.length
                            isSentenceSelecting = false
                            physicalCandidatePageIndex = 0
                            updateComposingDisplay()
                            return@setOnClickListener
                        }
                    }
                    if (isHomophoneSelectionMode) {
                        if (entry.word.startsWith("✔")) {
                            exitHomophoneSelectionMode()
                        } else {
                            applyHomophoneReplacement(entry)
                        }
                    } else {
                        selectCandidate(entry)
                    }
                }
            }

            // 除錯記錄：候選字落指與放開，並標出按下到放開之間候選列是否被重畫（重畫會讓放開時點到別的字）
            val shownWord = displayWord
            val shownIndex = i
            tv.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        candidateTouchGen = candidateRenderGen
                        debugLog("BopomofoIME_Touch") { "cand down idx=$shownIndex word=$shownWord at=%.0f,%.0fpx size=%dx%dpx sinceRender=%dms".format(ev.x, ev.y, v.width, v.height, SystemClock.uptimeMillis() - candidateRenderUptime) }
                    }
                    MotionEvent.ACTION_UP -> debugLog("BopomofoIME_Touch") { "cand up idx=$shownIndex word=$shownWord held=${ev.eventTime - ev.downTime}ms rerendered=${candidateRenderGen != candidateTouchGen}" }
                    MotionEvent.ACTION_CANCEL -> debugLog("BopomofoIME_Touch") { "cand cancel idx=$shownIndex word=$shownWord rerendered=${candidateRenderGen != candidateTouchGen}" }
                }
                false
            }

            tv.setOnLongClickListener {
                if (isZhuyinHeader) {
                    triggerHapticFeedback(HapticType.MODE_SWITCH)
                    fullZhuyinBuffer.clear()
                    currentInputConnection?.setComposingText("", 1)
                    currentInputConnection?.finishComposingText()
                    clearCandidateBar()
                    return@setOnLongClickListener true
                }
                triggerHapticFeedback(HapticType.MODE_SWITCH)
                openCustomWordBuilder(entry)
                true
            }

            tv.visibility = View.VISIBLE
        }

        for (i in totalRenderCount until candidateTextViewPool.size) {
            candidateTextViewPool[i].visibility = View.GONE
        }
        candidateScroll?.scrollTo(0, 0)
        candidateScroll?.post {
            val canScroll = candidateContainer.width > (candidateScroll?.width ?: 0)
            candidateMoreIndicator?.visibility = if (canScroll && !isPhysicalMode) View.VISIBLE else View.GONE
        }
    }

    private fun getCurrentComposingText(): String {
        if (customComposingWord != null) return customComposingWord!!
        if (fullZhuyinBuffer.isNotEmpty() || isHardwareKeyboardConnected || currentMode == KeyboardMode.ZHUYIN_FULL) {
            if (fullZhuyinBuffer.isNotEmpty()) {
                return engine.searchFullZhuyin(fullZhuyinBuffer.toString()).firstOrNull()?.word ?: fullZhuyinBuffer.toString()
            }
        }
        return engine.getTopComposingWord()
    }

    /**
     * 自建自有詞編輯模式：
     * 長按任意候選詞進入。支援：
     * 1. 逐字切換修改（點選第 1 字、第 2 字、第 3 字... 換同音字）
     * 2. 保留原系統詞典完整性，絕不破壞原詞條
     * 3. 點選【✔ 建立自有詞】後，將新詞 + 注音以置頂權重 (50,000,000) 存入個人詞庫（learnWord）
     * 4. 立即上屏並智慧消費對應按鍵序列
     */
    private fun openCustomWordBuilder(entry: DictEntry) {
        val word = entry.word.filter { it != '✔' && it != ' ' }
        if (word.isEmpty()) return

        // 關閉候選格柵與符號抽屜，防止介面重疊
        closeCandidateGrid()
        if (::layoutSymbolPanel.isInitialized) {
            layoutSymbolPanel.visibility = View.GONE
        }
        dismissHomophonePopup()

        editingCustomWordEntry = entry
        editingCustomWordChars.clear()
        editingCustomWordChars.addAll(word.map { it.toString() })

        // 依詞長解析各字對應的注音音節
        val rawZhuyin = entry.zhuyin
        val splitSyllables = com.bopomofo.t9ime.engine.SyllableManager.splitFullZhuyin(rawZhuyin, word.length)
        editingCustomWordSyllables.clear()
        if (splitSyllables != null && splitSyllables.size == word.length) {
            editingCustomWordSyllables.addAll(splitSyllables)
        } else if (rawZhuyin.contains(" ")) {
            val parts = rawZhuyin.split(" ").filter { it.isNotEmpty() }
            if (parts.size == word.length) {
                editingCustomWordSyllables.addAll(parts)
            } else {
                editingCustomWordSyllables.addAll(word.map { engine.getZhuyinForChar(it) })
            }
        } else {
            editingCustomWordSyllables.addAll(word.map { engine.getZhuyinForChar(it) })
        }

        editingSelectedCharIndex = 0
        editingCurrentToneFilter = null
        isCustomWordBuilderOpen = true
        layoutCustomWordBuilder?.visibility = View.VISIBLE
        // 編輯面板內容多：暫時把鍵盤區拉高（直向至少 340dp），關閉面板時由 applyAdaptiveKeyboardHeight 還原
        if (::layoutMainFrame.isInitialized) {
            val wantPx = ((if (isPhoneLandscapeMode()) 230 else 340) * resources.displayMetrics.density).toInt()
            if (layoutMainFrame.layoutParams.height < wantPx) {
                layoutMainFrame.layoutParams.height = wantPx
                layoutMainFrame.requestLayout()
            }
        }

        updateToneButtonsUI()
        renderWordBuilderChars()
        renderWordBuilderHomophones()

        btnWordBuilderConfirm?.setOnClickListener {
            triggerHapticFeedback(HapticType.COMMIT)
            confirmCustomWordAndCommit()
        }
    }

    private fun setToneFilter(tone: Char?) {
        triggerHapticFeedback(HapticType.KEY_PRESS)
        editingCurrentToneFilter = tone
        updateToneButtonsUI()
        renderWordBuilderHomophones()
    }

    private fun updateToneButtonsUI() {
        val accentColor = ContextCompat.getColor(this, R.color.kb_accent)
        val normalColor = ContextCompat.getColor(this, R.color.kb_text_primary)
        val buttons = listOf(
            Pair(btnToneAll, null),
            Pair(btnTone1, ' '),
            Pair(btnTone2, 'ˊ'),
            Pair(btnTone3, 'ˇ'),
            Pair(btnTone4, 'ˋ'),
            Pair(btnTone5, '˙')
        )
        for ((btn, tone) in buttons) {
            val isSelected = (editingCurrentToneFilter == tone)
            btn?.setTextColor(if (isSelected) accentColor else normalColor)
            btn?.setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
            btn?.setBackgroundResource(if (isSelected) R.drawable.bg_key_action else R.drawable.bg_candidate_more)
        }
    }

    private fun closeCustomWordBuilder() {
        isCustomWordBuilderOpen = false
        layoutCustomWordBuilder?.visibility = View.GONE
        applyAdaptiveKeyboardHeight()
        editingCustomWordEntry = null
        editingCustomWordChars.clear()
        editingCustomWordSyllables.clear()
        editingSelectedCharIndex = 0
        editingCurrentToneFilter = null
    }

    private fun renderWordBuilderChars() {
        val container = containerWordBuilderChars ?: return
        container.removeAllViews()

        val density = resources.displayMetrics.density
        for (i in editingCustomWordChars.indices) {
            val charStr = editingCustomWordChars[i]
            val syl = editingCustomWordSyllables.getOrNull(i) ?: ""
            val isSelected = (i == editingSelectedCharIndex)

            val charBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding((18 * density).toInt(), (6 * density).toInt(), (18 * density).toInt(), (6 * density).toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins((4 * density).toInt(), (2 * density).toInt(), (4 * density).toInt(), (2 * density).toInt())
                }
                layoutParams = lp

                if (isSelected) {
                    setBackgroundResource(R.drawable.bg_key_action)
                } else {
                    setBackgroundResource(R.drawable.bg_candidate_more)
                }

                isClickable = true
                isFocusable = true
                setOnClickListener {
                    triggerHapticFeedback()
                    editingSelectedCharIndex = i
                    editingCurrentToneFilter = null
                    updateToneButtonsUI()
                    renderWordBuilderChars()
                    renderWordBuilderHomophones()
                }
            }

            val tvChar = TextView(this).apply {
                text = if (isSimplified) ChineseConverter.toSimplified(charStr) else charStr
                textSize = 28f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (isSelected) ContextCompat.getColor(context, R.color.kb_accent) else ContextCompat.getColor(context, R.color.kb_text_primary))
                gravity = Gravity.CENTER
            }

            val tvSyl = TextView(this).apply {
                text = if (syl.isNotEmpty()) syl else "第${i + 1}字"
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.kb_text_secondary))
                gravity = Gravity.CENTER
            }

            charBox.addView(tvChar)
            charBox.addView(tvSyl)
            container.addView(charBox)
        }
    }

    private fun renderWordBuilderHomophones() {
        val container = containerWordBuilderHomophones ?: return
        container.removeAllViews()

        if (editingSelectedCharIndex !in editingCustomWordChars.indices) return
        val currentChar = editingCustomWordChars[editingSelectedCharIndex].firstOrNull() ?: return
        val currentSyllable = editingCustomWordSyllables.getOrNull(editingSelectedCharIndex) ?: ""
        val cleanSyllable = currentSyllable.filter { it !in "ˇˋˊ˙ " }.ifEmpty {
            engine.getZhuyinForChar(currentChar).filter { it !in "ˇˋˊ˙ " }
        }

        val sylDisplay = if (currentSyllable.isNotEmpty()) "($currentSyllable)" else ""
        val toneDisplay = when (editingCurrentToneFilter) {
            ' ' -> " [一聲 ¯]"
            'ˊ' -> " [二聲 ˊ]"
            'ˇ' -> " [三聲 ˇ]"
            'ˋ' -> " [四聲 ˋ]"
            '˙' -> " [輕聲 ˙]"
            else -> " [全部聲調]"
        }
        tvWordBuilderHint?.text = "點選替換第 ${editingSelectedCharIndex + 1} 字【$currentChar】$sylDisplay$toneDisplay："

        val homophones = engine.getCharsForSyllable(cleanSyllable, editingCurrentToneFilter)
        val density = resources.displayMetrics.density

        val columns = 3
        var rowLayout: LinearLayout? = null

        for ((idx, entry) in homophones.withIndex()) {
            if (idx % columns == 0) {
                rowLayout = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = (4 * density).toInt()
                    }
                }
                container.addView(rowLayout)
            }

            val wordBtn = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                val displayWord = if (isSimplified) ChineseConverter.toSimplified(entry.word) else entry.word
                val zy = if (entry.zhuyin.isNotEmpty()) " ${entry.zhuyin}" else ""
                text = "$displayWord$zy"
                textSize = 19f
                setTextColor(ContextCompat.getColor(context, R.color.kb_text_primary))
                setBackgroundResource(R.drawable.bg_candidate_more)
                setPadding(0, (12 * density).toInt(), 0, (12 * density).toInt())

                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (2 * density).toInt()
                    marginEnd = (2 * density).toInt()
                }
                layoutParams = lp

                setOnClickListener {
                    triggerHapticFeedback(HapticType.KEY_PRESS)
                    editingCustomWordChars[editingSelectedCharIndex] = entry.word
                    if (entry.zhuyin.isNotEmpty()) {
                        editingCustomWordSyllables[editingSelectedCharIndex] = entry.zhuyin
                    }
                    if (editingSelectedCharIndex < editingCustomWordChars.size - 1) {
                        editingSelectedCharIndex++
                        editingCurrentToneFilter = null
                        updateToneButtonsUI()
                    }
                    renderWordBuilderChars()
                    renderWordBuilderHomophones()
                }
            }
            rowLayout?.addView(wordBtn)
        }
    }

    private fun confirmCustomWordAndCommit() {
        val originalEntry = editingCustomWordEntry ?: return
        val newWord = editingCustomWordChars.joinToString("")
        val newZhuyin = editingCustomWordSyllables.joinToString(" ")

        // 1. 正式以高權重 (50,000,000) 寫入個人自有詞庫（UserDictionary）
        engine.learnCustomWord(newWord, newZhuyin)

        // 2. 構建自有詞 entry 並上屏
        val finalEntry = DictEntry(newWord, newZhuyin, 50_000_000, consumedKeys = originalEntry.consumedKeys)
        closeCustomWordBuilder()

        selectCandidate(finalEntry)

        android.widget.Toast.makeText(this, "已成功建立自有詞：【$newWord】", android.widget.Toast.LENGTH_SHORT).show()
    }

    /**
     * 底線文字選取同音替換模式：
     * 當使用者在輸入區長按或點選底線候選字中的某個字時，候選列切換為同音/同拼法候選字。
     */
    private fun enterHomophoneSelectionMode(charIndex: Int) {
        val currentWord = getCurrentComposingText()
        if (charIndex !in currentWord.indices) return

        isHomophoneSelectionMode = true
        homophoneCharIndex = charIndex
        val targetChar = currentWord[charIndex]
        val userSyllable = composingSyllables.getOrNull(charIndex)
            ?: if (fullZhuyinBuffer.isNotEmpty()) fullZhuyinBuffer.toString()
            else engine.getComposingSyllableAt(charIndex)

        val homophones = if (!userSyllable.isNullOrEmpty()) {
            val list = engine.searchFullZhuyin(userSyllable).filter { it.word.length == 1 }
            if (list.isNotEmpty()) list else engine.getHomophonesForChar(targetChar, userSyllable)
        } else {
            engine.getHomophonesForChar(targetChar)
        }
        val candidateItems = mutableListOf<DictEntry>()

        // 第一項：原字確認項（可點擊保持原字或取消同音模式）
        val origZy = engine.getZhuyinForChar(targetChar)
        candidateItems.add(DictEntry("✔ $targetChar", origZy, 999_999_999))

        for (h in homophones) {
            if (h.word != targetChar.toString()) {
                candidateItems.add(h)
            }
        }

        updateCandidateBar(candidateItems)

        // 同步彈出懸浮同音字選單，確保在任何 App 輸入框長按時能直觀看到選單
        dismissHomophonePopup()
        try {
            if (::candidateContainer.isInitialized) {
                val popup = android.widget.PopupMenu(this, candidateContainer)
                activeHomophonePopup = popup
                popup.menu.add(0, 0, 0, "✔ 保持原字【$targetChar】")
                for ((index, homo) in homophones.withIndex()) {
                    if (homo.word != targetChar.toString()) {
                        val displayHomo = if (isSimplified) ChineseConverter.toSimplified(homo.word) else homo.word
                        popup.menu.add(0, index + 1, index + 1, displayHomo)
                    }
                }
                popup.setOnMenuItemClickListener { menuItem ->
                    triggerHapticFeedback(HapticType.COMMIT)
                    if (menuItem.itemId > 0) {
                        val chosen = homophones[menuItem.itemId - 1]
                        applyHomophoneReplacement(chosen)
                    } else {
                        exitHomophoneSelectionMode()
                    }
                    true
                }
                popup.setOnDismissListener {
                    if (activeHomophonePopup === popup) {
                        activeHomophonePopup = null
                    }
                }
                popup.show()
            }
        } catch (_: Exception) {}
    }

    private fun applyHomophoneReplacement(entry: DictEntry) {
        dismissHomophonePopup()
        val baseWord = getCurrentComposingText()
        if (homophoneCharIndex in baseWord.indices) {
            val sb = StringBuilder(baseWord)
            sb.setCharAt(homophoneCharIndex, entry.word[0])
            val newWord = sb.toString()
            customComposingWord = newWord
            val zhuyin = if (entry.zhuyin.isNotEmpty()) entry.zhuyin else engine.getZhuyinForChar(entry.word[0])
            replacedCharsMap[homophoneCharIndex] = Pair(entry.word, zhuyin)

            // 更新輸入框底線組字預覽（保持底線未確認狀態，讓使用者可繼續修改其他字）
            val finalPreview = if (isSimplified) ChineseConverter.toSimplified(newWord) else newWord
            if (!shouldBypassInlineComposing()) {
                currentInputConnection?.setComposingText(finalPreview, 1)
            }

            val nextIndex = homophoneCharIndex + 1
            if (isHardwareKeyboardConnected && nextIndex < newWord.length) {
                enterHomophoneSelectionMode(nextIndex)
                return
            }
        }
        exitHomophoneSelectionMode()
    }

    private fun exitHomophoneSelectionMode() {
        dismissHomophonePopup()
        isHomophoneSelectionMode = false
        homophoneCharIndex = -1
        val baseCandidates = if (currentMode == KeyboardMode.ZHUYIN_FULL) {
            engine.searchFullZhuyin(fullZhuyinBuffer.toString())
        } else {
            engine.getCandidates()
        }
        if (customComposingWord != null) {
            val preview = customComposingWord!!
            val candidates = mutableListOf<DictEntry>()
            candidates.add(DictEntry(preview, "", 100_000_000))
            candidates.addAll(baseCandidates.filter { it.word != preview })
            updateCandidateBar(candidates)
        } else {
            updateCandidateBar(baseCandidates)
        }
    }

    private fun showNextWordPredictions(word: String) {
        if (word.isEmpty()) {
            clearCandidateBar()
            return
        }

        val predictions = engine.getNextWordPredictions(word)
        if (predictions.isNotEmpty()) {
            updateCandidateBar(predictions)
        } else {
            clearCandidateBar()
        }
    }

    private fun selectCandidate(entry: DictEntry) {
        if (entry.word.startsWith("【")) return
        // 九鍵「部分上屏」候選：只涵蓋前幾個按鍵，先上屏此詞，其餘按鍵繼續組字
        val picksCustomWord = customComposingWord != null && (entry.word == engine.getTopComposingWord() || entry.word == customComposingWord)
        if (currentMode == KeyboardMode.ZHUYIN && !isHomophoneSelectionMode) {
            val partial = if (picksCustomWord) topT9Commit().partial
                else entry.takeIf { ComposingCommit.isPartial(it, engine.cleanKeyCount()) }
            if (partial != null) {
                commitPartialWord(partial)
                return
            }
        }
        val wordToCommit = if (picksCustomWord) {
            customComposingWord!!
        } else {
            entry.word
        }
        val skipped = skippedCandidates(entry)
        commitProcessedWordWithUserDict(
            wordToCommit, entry.zhuyin, explicitPick = skipped != null, skipped = skipped ?: emptyList(), weight = entry.weight
        )
    }

    /** 接受預設時，排在後面的同長度候選（前 4 個），供引擎把它們累積的正向分數打折 */
    private fun acceptCompetitors(word: String): List<DictEntry> =
        ComposingCommit.competitors(currentCandidateList, word)

    /**
     * 選的是第一名＝接受預設，回傳 null；選了第一名以外的候選才是「偏離預設的明確選擇」，
     * 回傳被跳過的前面幾名（供負向學習）。以畫面上實際的候選列為準：全鍵盤與實體鍵盤的候選不在 engine.getCandidates() 裡。
     */
    private fun skippedCandidates(entry: DictEntry): List<DictEntry>? = ComposingCommit.skippedBefore(
        currentCandidateList, entry, customComposingWord,
        composing = engine.hasComposing() || fullZhuyinBuffer.isNotEmpty() || composingSentence.isNotEmpty()
    )

    /**
     * 九鍵「部分上屏」：確認第一個詞並上屏，剩下的按鍵留在輸入序列繼續組字。
     * 學習行為與一般選字相同（密碼欄位 / 無痕模式不學習）。
     */
    private fun commitPartialWord(entry: DictEntry) {
        val word = entry.word
        lastUserTypingTime = SystemClock.uptimeMillis()
        engine.markCommit(word.length)
        if (isPersonalizedLearningAllowed()) {
            val skipped = skippedCandidates(entry)
            if (skipped != null) engine.learnPick(word, entry.zhuyin, skipped, entry.weight)
            else engine.acceptWord(word, entry.zhuyin.ifBlank { null }, acceptCompetitors(word))
            for ((_, pair) in replacedCharsMap) engine.learnWord(pair.first, pair.second)
            val prev = freshContextWord()
            if (prev != null && prev != word && prev.length in 1..8 && word.length in 1..8) {
                engine.learnBigram(prev, word, if (skipped != null) 500 else 250)
            }
        }
        lastCommittedWord = word
        lastCommitUptime = SystemClock.uptimeMillis()
        engine.currentContextWord = word

        val remaining = engine.consumePrefixKeys(entry.consumedKeys)

        customComposingWord = null
        isHomophoneSelectionMode = false
        homophoneCharIndex = -1
        replacedCharsMap.clear()
        lastComposingStart = -1
        lastComposingEnd = -1
        physicalCandidatePageIndex = 0

        val finalText = if (isSimplified) ChineseConverter.toSimplified(word) else word
        safeCommitText(finalText)
        refreshUI(remaining)
    }

    // ───────── 按偏鄰鍵糾錯：停手後才補候選，打字途中候選完全不變 ─────────
    private var slipCorrectionRunnable: Runnable? = null

    private fun cancelSlipCorrection() {
        slipCorrectionRunnable?.let { mainHandler.removeCallbacks(it) }
        slipCorrectionRunnable = null
    }

    private fun scheduleSlipCorrection() {
        cancelSlipCorrection()
        val level = PreferencesRepository.getSlipCorrectionLevel(this)
        if (level <= 0) return
        val keysAtSchedule = engine.getCurrentKeys()
        val task = Runnable {
            slipCorrectionRunnable = null
            // 期間又打了鍵、退格或已上屏就作廢
            if (currentMode != KeyboardMode.ZHUYIN || !engine.hasComposing()) return@Runnable
            if (engine.getCurrentKeys() != keysAtSchedule) return@Runnable
            engine.applySlipCorrection(level)?.let { refreshUI(it) }
        }
        slipCorrectionRunnable = task
        mainHandler.postDelayed(task, SLIP_CORRECTION_IDLE_MS)
    }

    /**
     * 檢查是否允許個人化學習（密碼欄位與無痕模式下強制停用學習，守護使用者隱私）
     * 「鎖定詞序」開著時也不再學習：候選順序不再隨使用改變（已學到的照舊生效，自建詞不受影響）。
     */
    private fun isPersonalizedLearningAllowed(): Boolean {
        if (isCurrentInputPassword()) return false
        if (PreferencesRepository.isCandidateOrderLocked(this)) return false
        val editorInfo = currentInputEditorInfo ?: return true
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            if ((editorInfo.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) {
                return false
            }
        }
        return true
    }

    /**
     * 實體鍵盤整句上屏：以片語（實際讀音）學習，而非把整句當成一個詞學進詞庫。
     */
    private fun commitPhysicalSentence(sentence: String) {
        val syllables = composingSyllables.toList()
        val pinned = pinnedSentenceChars.toMap()
        if (isPersonalizedLearningAllowed() && !sentence.startsWith("【")) {
            val words = engine.learnCommittedSentence(sentence, syllables, pinned, freshContextWord())
            for ((_, pair) in replacedCharsMap) engine.learnWord(pair.first, pair.second)
            // 上下文記為最後一個詞，其餘重設交給 commit 流程（learn=false 避免再學整句）
            commitProcessedWordWithUserDict(sentence, learn = false)
            words.lastOrNull()?.let { lastCommittedWord = it; engine.currentContextWord = it }
        } else {
            commitProcessedWordWithUserDict(sentence, learn = false)
        }
    }

    /**
     * 詞彙確認上屏與個人詞庫記憶（等確定出去才紀錄成優選）
     */
    /**
     * @param explicitPick true＝使用者在候選中偏離預設、明確選了這個詞（才算偏好，加次數）；
     *   false＝接受預設（點第一名、空白、Enter）：不新建、不加次數，只讓已學過的詞維持新鮮，詞對只學較弱的量。
     */
    private fun commitProcessedWordWithUserDict(
        word: String, zhuyin: String = "", learn: Boolean = true, explicitPick: Boolean = true,
        skipped: List<DictEntry> = emptyList(), weight: Int = 0
    ) {
        if (word.startsWith("【")) return
        var effectiveLastWord = word
        engine.markCommit(word.length)
        if (learn && isPersonalizedLearningAllowed()) {
            if (word.length <= 4) {
                if (explicitPick) engine.learnPick(word, zhuyin, skipped, weight)
                else engine.acceptWord(word, zhuyin.ifBlank { null }, acceptCompetitors(word))
                val prev = freshContextWord()
                if (prev != null && prev != word && prev.length in 1..8 && word.length in 1..8) {
                    engine.learnBigram(prev, word, if (explicitPick) 500 else 250)
                }
            } else {
                val syls = com.bopomofo.t9ime.engine.SyllableManager.splitFullZhuyin(zhuyin, word.length)
                if (syls != null && syls.size == word.length) {
                    val words = engine.learnCommittedSentence(word, syls, emptyMap(), freshContextWord())
                    words.lastOrNull()?.let { effectiveLastWord = it }
                }
            }

            // 記錄個別替換字及其注音，等確定出去才紀錄成優選
            for ((_, pair) in replacedCharsMap) {
                engine.learnWord(pair.first, pair.second)
            }
        }
        lastCommittedWord = effectiveLastWord
        lastCommitUptime = SystemClock.uptimeMillis()
        engine.currentContextWord = effectiveLastWord

        // 3. 重設組字狀態
        customComposingWord = null
        replacedCharsMap.clear()
        isHomophoneSelectionMode = false
        homophoneCharIndex = -1
        lastComposingStart = -1
        lastComposingEnd = -1
        composingSentence.clear()
        composingSyllables.clear()
        pinnedSentenceChars.clear()
        sentenceCursor = 0
        isSentenceSelecting = false
        physicalCandidatePageIndex = 0
        isSymbolLeadMode = false

        if (isHardwareKeyboardConnected && !isPhysicalKeyboardPresent()) {
            isHardwareKeyboardConnected = false
            updateHardwareKeyboardState()
        }

        engine.clear()
        fullZhuyinBuffer.clear()
        val finalText = if (isSimplified) ChineseConverter.toSimplified(word) else word
        safeCommitText(finalText)
        if (::handwritingCanvas.isInitialized) {
            handwritingCanvas.clearCanvas()
        }
        updateLeftZhuyinCombos()
        updateZhuyinFullPreview()
        showNextWordPredictions(word)
    }

    /**
     * 監聽輸入框游標與選取區變更：
     * 當使用者在輸入文字區內「長按選取」或點選底線候選字其中之一時，觸發同音字替換模式
     */
    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)

        // 1. 打字中冷卻防護：鍵盤輸入後 800ms 內的所有 selection 變動皆為打字產生的游標移動，絕不觸發改字視窗
        if (SystemClock.uptimeMillis() - lastUserTypingTime < 800L) {
            return
        }

        // 2. 只有在使用者真的進行「長按選取」（newSelStart != newSelEnd）時才視為長按改字：
        // 一般光標移動或點擊時 newSelStart == newSelEnd，絕不觸發！
        if (newSelStart == newSelEnd) {
            return
        }

        if (candidatesStart >= 0) {
            lastComposingStart = candidatesStart
            lastComposingEnd = candidatesEnd
        }

        val hasComposing = engine.hasComposing() || fullZhuyinBuffer.isNotEmpty()
        if (!hasComposing) {
            lastComposingStart = -1
            lastComposingEnd = -1
            dismissHomophonePopup()
            return
        }

        val currentWord = getCurrentComposingText()
        if (currentWord.isEmpty()) return

        val cStart = if (candidatesStart >= 0) candidatesStart else lastComposingStart
        val cEnd = if (candidatesEnd >= 0) candidatesEnd else lastComposingEnd

        if (cStart >= 0 && cEnd > cStart) {
            val selMin = minOf(newSelStart, newSelEnd)
            val selMax = maxOf(newSelStart, newSelEnd)
            // 選取範圍與組字區間有重疊
            if (selMin in cStart until cEnd || selMax in (cStart + 1)..cEnd) {
                val offset = (selMin - cStart).coerceIn(0, currentWord.length - 1)
                if (isHomophoneSelectionMode && homophoneCharIndex == offset) {
                    return
                }
                triggerHapticFeedback()
                enterHomophoneSelectionMode(offset)
            }
        }
    }

    // 實體鍵盤大千注音鍵位映射表 (標準 PC 鍵盤注音符號對應)
    private val DAQIAN_KEY_MAP = mapOf(
        KeyEvent.KEYCODE_1 to 'ㄅ', KeyEvent.KEYCODE_Q to 'ㄆ', KeyEvent.KEYCODE_A to 'ㄇ', KeyEvent.KEYCODE_Z to 'ㄈ',
        KeyEvent.KEYCODE_2 to 'ㄉ', KeyEvent.KEYCODE_W to 'ㄊ', KeyEvent.KEYCODE_S to 'ㄋ', KeyEvent.KEYCODE_X to 'ㄌ',
        KeyEvent.KEYCODE_E to 'ㄍ', KeyEvent.KEYCODE_D to 'ㄎ', KeyEvent.KEYCODE_C to 'ㄏ',
        KeyEvent.KEYCODE_R to 'ㄐ', KeyEvent.KEYCODE_F to 'ㄑ', KeyEvent.KEYCODE_V to 'ㄒ',
        KeyEvent.KEYCODE_5 to 'ㄓ', KeyEvent.KEYCODE_T to 'ㄔ', KeyEvent.KEYCODE_G to 'ㄕ', KeyEvent.KEYCODE_B to 'ㄖ',
        KeyEvent.KEYCODE_Y to 'ㄗ', KeyEvent.KEYCODE_H to 'ㄘ', KeyEvent.KEYCODE_N to 'ㄙ',
        KeyEvent.KEYCODE_U to 'ㄧ', KeyEvent.KEYCODE_J to 'ㄨ', KeyEvent.KEYCODE_M to 'ㄩ',
        KeyEvent.KEYCODE_8 to 'ㄚ', KeyEvent.KEYCODE_I to 'ㄛ', KeyEvent.KEYCODE_K to 'ㄜ', KeyEvent.KEYCODE_COMMA to 'ㄝ',
        KeyEvent.KEYCODE_9 to 'ㄞ', KeyEvent.KEYCODE_O to 'ㄟ', KeyEvent.KEYCODE_L to 'ㄠ', KeyEvent.KEYCODE_PERIOD to 'ㄡ',
        KeyEvent.KEYCODE_0 to 'ㄢ', KeyEvent.KEYCODE_P to 'ㄣ', KeyEvent.KEYCODE_SEMICOLON to 'ㄤ',
        KeyEvent.KEYCODE_SLASH to 'ㄥ', // 大千標準：斜線 / 對應 ㄥ
        KeyEvent.KEYCODE_MINUS to 'ㄦ', // 大千標準：減號 - 對應 ㄦ
        // 聲調鍵 (3 4 6 7)
        KeyEvent.KEYCODE_3 to 'ˇ', // 三聲
        KeyEvent.KEYCODE_4 to 'ˋ', // 四聲
        KeyEvent.KEYCODE_6 to 'ˊ', // 二聲
        KeyEvent.KEYCODE_EQUALS to 'ˊ', // = 鍵對應二聲（大千標準，與 6 鍵重複但符合習慣）
        KeyEvent.KEYCODE_7 to '˙'  // 輕聲
    )

    // ==========================================
    // 新酷音 / PIME 標準組句、游標編輯與退位刪除核心
    // ==========================================

    private fun updateComposingDisplay() {
        if (composingSentence.isEmpty() && fullZhuyinBuffer.isEmpty()) {
            if (!shouldBypassInlineComposing()) {
                currentInputConnection?.setComposingText("", 1)
                currentInputConnection?.finishComposingText()
            }
            clearCandidateBar()
            updateZhuyinFullPreview()
            return
        }

        val sb = StringBuilder()
        val cursor = sentenceCursor.coerceIn(0, composingSentence.length)
        sb.append(composingSentence.substring(0, cursor))
        if (fullZhuyinBuffer.isNotEmpty()) {
            sb.append(fullZhuyinBuffer)
        }
        sb.append(composingSentence.substring(cursor))

        val displayText = if (isSimplified) ChineseConverter.toSimplified(sb.toString()) else sb.toString()
        if (!shouldBypassInlineComposing()) {
            currentInputConnection?.setComposingText(displayText, 1)
        }
        updateZhuyinFullPreview()

        // 候選列更新
        if (isSentenceSelecting && cursor < composingSentence.length) {
            val userSyllable = composingSyllables.getOrNull(cursor)
            val candidates = if (!userSyllable.isNullOrEmpty()) {
                val fullMatches = engine.searchFullZhuyin(userSyllable)
                val singleChars = fullMatches.filter { it.word.length == 1 }
                val homophones = engine.getHomophonesForChar(composingSentence[cursor], userSyllable)
                (singleChars + homophones).distinctBy { it.word }
            } else {
                val targetChar = composingSentence[cursor]
                engine.getHomophonesForChar(targetChar)
            }
            updateCandidateBar(candidates)
        } else if (fullZhuyinBuffer.isNotEmpty()) {
            val tailCandidates = engine.searchFullZhuyin(fullZhuyinBuffer.toString())
            if (composingSyllables.isNotEmpty()) {
                val allSyllables = composingSyllables + listOf(fullZhuyinBuffer.toString())
                val combinedCandidates = mutableListOf<DictEntry>()
                val evalSyllables = if (allSyllables.size > 4) allSyllables.takeLast(4) else allSyllables
                val bestSentence = engine.findBestSentenceFromSyllables(evalSyllables, pinnedSentenceChars).joinToString("")
                if (bestSentence.isNotEmpty()) {
                    combinedCandidates.add(DictEntry(bestSentence, allSyllables.joinToString(" "), 999_999_999))
                }
                val cleanCombined = (composingSyllables.joinToString("") + fullZhuyinBuffer.toString()).filter { it !in "ˇˋˊ˙ " }
                if (cleanCombined.isNotEmpty()) {
                    val exact = engine.getExactZhuyinWords(cleanCombined)
                    if (exact.isNotEmpty()) combinedCandidates.addAll(exact)
                    if (cleanCombined.length in 2..4) {
                        val initials = engine.searchInitials(cleanCombined)
                        if (initials.isNotEmpty()) combinedCandidates.addAll(initials)
                    }
                }
                val finalCandidates = (combinedCandidates + tailCandidates).distinctBy { it.word }
                updateCandidateBar(finalCandidates)
            } else {
                // 單音節輸入直通，零額外負擔，超輕量流暢響應
                updateCandidateBar(tailCandidates)
            }
        } else if (composingSentence.isNotEmpty()) {
            val currentSentenceStr = composingSentence.toString()
            val topEntry = DictEntry(currentSentenceStr, composingSyllables.joinToString(" "), 999_999_999)
            val cleanKey = composingSyllables.joinToString("") { it.filter { c -> c !in "ˇˋˊ˙ " } }
            val exactWords = if (cleanKey.isNotEmpty()) engine.getExactZhuyinWords(cleanKey) else emptyList()
            val initialWords = if (cleanKey.length >= 2) engine.searchInitials(cleanKey) else emptyList()
            val candidates = if (composingSyllables.size == 1) {
                val singleSyllable = composingSyllables[0]
                val singleMatches = engine.searchFullZhuyin(singleSyllable).filter { it.word.length == 1 }
                val homophones = if (currentSentenceStr.isNotEmpty()) engine.getHomophonesForChar(currentSentenceStr[0], singleSyllable) else emptyList()
                val singleCandidates = (singleMatches + homophones).distinctBy { it.word }
                (listOf(topEntry) + singleCandidates + exactWords).distinctBy { it.word }
            } else {
                (listOf(topEntry) + exactWords + initialWords).distinctBy { it.word }
            }
            updateCandidateBar(candidates)
        } else {
            clearCandidateBar()
        }
    }

    /**
     * 依據已輸入之音節序列（如 ["ㄓ", "ㄉㄠˋ"]）與手動選字釘住紀錄，重新動態規劃計算最佳整句
     */
    private fun recalculateSentenceFromSyllables(skipUiUpdate: Boolean = false) {
        if (composingSyllables.isEmpty()) {
            composingSentence.clear()
            sentenceCursor = 0
            isSentenceSelecting = false
            if (!skipUiUpdate) updateComposingDisplay()
            return
        }

        // 調用新酷音/PIME Viterbi DP 演算法，跨音節動態選出最高權重詞組（如 ㄓ + ㄉㄠˋ -> 知道）
        val words = engine.findBestSentenceFromSyllables(composingSyllables, pinnedSentenceChars)
        val combined = words.joinToString("")
        composingSentence.clear()
        composingSentence.append(combined)
        sentenceCursor = composingSentence.length
        if (!skipUiUpdate) updateComposingDisplay()
    }

    private fun commitCurrentSyllableToSentence(toneChar: Char? = null, skipUiUpdate: Boolean = false) {
        if (fullZhuyinBuffer.isEmpty()) return
        val zy = if (toneChar != null) fullZhuyinBuffer.toString() + toneChar else fullZhuyinBuffer.toString()
        composingSyllables.add(zy)
        fullZhuyinBuffer.clear()
        isSentenceSelecting = false
        recalculateSentenceFromSyllables(skipUiUpdate = skipUiUpdate)
    }

    private fun handlePhysicalBackspace(): Boolean {
        if (isCandidateGridOpen) {
            closeCandidateGrid()
            if (isHardwareKeyboardConnected) {
                layoutMainFrame.visibility = View.GONE
            }
        }

        // 1. 若有正在拼寫的注音符號，優先刪除注音符號
        if (fullZhuyinBuffer.isNotEmpty()) {
            fullZhuyinBuffer.deleteCharAt(fullZhuyinBuffer.length - 1)
            updateComposingDisplay()
            return true
        }

        // 2. 若當前沒有正在拼寫的注音，但音節序列不為空：刪除游標前方的音節與漢字
        if (composingSyllables.isNotEmpty()) {
            val delIdx = if (isSentenceSelecting && sentenceCursor in 0 until composingSyllables.size) {
                sentenceCursor
            } else {
                composingSyllables.size - 1
            }
            composingSyllables.removeAt(delIdx)
            pinnedSentenceChars.remove(delIdx)
            val newPinned = mutableMapOf<Int, String>()
            for ((k, v) in pinnedSentenceChars) {
                if (k < delIdx) newPinned[k] = v
                else if (k > delIdx) newPinned[k - 1] = v
            }
            pinnedSentenceChars.clear()
            pinnedSentenceChars.putAll(newPinned)
            recalculateSentenceFromSyllables()
            return true
        }

        if (composingSentence.isNotEmpty()) {
            val cursor = sentenceCursor.coerceIn(0, composingSentence.length)
            if (cursor > 0) {
                composingSentence.deleteCharAt(cursor - 1)
                sentenceCursor = cursor - 1
            } else {
                composingSentence.deleteCharAt(0)
            }
            isSentenceSelecting = false
            updateComposingDisplay()
            return true
        }

        // 3. 若句子與注音都為空：直接調用系統退格，徹底刪除輸入框更前面的已上屏文字！
        try {
            val ic = currentInputConnection
            if (ic != null) {
                var deleted = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    deleted = ic.deleteSurroundingTextInCodePoints(1, 0)
                }
                if (!deleted) {
                    deleted = ic.deleteSurroundingText(1, 0)
                }
                if (!deleted) {
                    sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                }
            }
        } catch (_: Exception) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        }
        return true
    }

    private fun handlePhysicalDpadLeft(): Boolean {
        if (fullZhuyinBuffer.isNotEmpty()) {
            commitCurrentSyllableToSentence(toneChar = null)
        }
        if (composingSentence.isNotEmpty()) {
            if (!isSentenceSelecting) {
                // 初次按左鍵：游標跳至末字，進入選字模式
                sentenceCursor = (composingSentence.length - 1).coerceAtLeast(0)
                isSentenceSelecting = true
            } else {
                // 繼續按左鍵：游標往前移一字
                if (sentenceCursor > 0) {
                    sentenceCursor--
                }
            }
            physicalCandidatePageIndex = 0
            updateComposingDisplay()
            return true
        }
        return false
    }

    private fun handlePhysicalDpadRight(): Boolean {
        if (composingSentence.isNotEmpty() && isSentenceSelecting) {
            if (sentenceCursor < composingSentence.length - 1) {
                sentenceCursor++
                physicalCandidatePageIndex = 0
                updateComposingDisplay()
                return true
            } else {
                // 移出末字：退出選字模式
                sentenceCursor = composingSentence.length
                isSentenceSelecting = false
                physicalCandidatePageIndex = 0
                updateComposingDisplay()
                return true
            }
        }
        return false
    }

    private fun handlePhysicalDpadDown(): Boolean {
        // 1. 若當前有注音未結算，結算入句
        if (fullZhuyinBuffer.isNotEmpty()) {
            commitCurrentSyllableToSentence(toneChar = null)
        }

        // 2. 若當前已有句子且尚未進入選字，按下方向鍵下直接進入選字模式（游標在句尾可選整詞，按左鍵可選單字）
        if (!isSentenceSelecting && composingSentence.isNotEmpty()) {
            sentenceCursor = composingSentence.length
            isSentenceSelecting = true
            physicalCandidatePageIndex = 0
            updateComposingDisplay()
            return true
        }

        // 3. 實體鍵盤改字與選字分頁：按向下鍵在各分頁間循環翻頁
        if (isSentenceSelecting) {
            if (physicalCandidatePages.isNotEmpty()) {
                val totalPages = physicalCandidatePages.size
                if (totalPages > 1) {
                    physicalCandidatePageIndex = (physicalCandidatePageIndex + 1) % totalPages
                    updateCandidateBar(currentCandidateList)
                }
            }
            return true
        }
        return false
    }

    private fun handlePhysicalDpadUp(): Boolean {
        // 實體鍵盤改字與選字分頁：按向上鍵翻回上一頁候選字
        if (physicalCandidatePageIndex > 0) {
            physicalCandidatePageIndex--
            updateCandidateBar(currentCandidateList)
            return true
        } else if (isSentenceSelecting) {
            // 第一頁再按向上鍵：收合候選字選單，回到句尾
            sentenceCursor = composingSentence.length
            isSentenceSelecting = false
            updateComposingDisplay()
            return true
        }
        return false
    }

    private fun handlePhysicalNumberSelect(number: Int): Boolean {
        if (number !in 1..MAX_PHYSICAL_PAGE_SIZE) {
            return false
        }
        val currentPage = physicalCandidatePages.getOrElse(physicalCandidatePageIndex) { emptyList() }
        val itemIndex = number - 1
        val chosen = currentPage.getOrNull(itemIndex) ?: currentCandidateList.getOrNull(itemIndex) ?: return false

        // 1. 若處於整句選字/改字模式
        if (isSentenceSelecting) {
            if (sentenceCursor < composingSentence.length) {
                // 逐字改字模式：替換游標所在單字
                val newChar = chosen.word[0].toString()
                pinnedSentenceChars[sentenceCursor] = newChar
                val nextCursor = if (sentenceCursor < composingSentence.length - 1) sentenceCursor + 1 else composingSentence.length
                val stillSelecting = nextCursor < composingSentence.length
                recalculateSentenceFromSyllables(skipUiUpdate = true)
                sentenceCursor = nextCursor
                isSentenceSelecting = stillSelecting
                physicalCandidatePageIndex = 0
                updateComposingDisplay()
                return true
            } else {
                // 整詞/整句選字模式：替換整詞
                composingSentence.clear()
                composingSentence.append(chosen.word)
                pinnedSentenceChars.clear()
                for (idx in chosen.word.indices) {
                    pinnedSentenceChars[idx] = chosen.word[idx].toString()
                }
                sentenceCursor = composingSentence.length
                isSentenceSelecting = false
                physicalCandidatePageIndex = 0
                updateComposingDisplay()
                return true
            }
        }

        // 2. 符號前導模式
        if (isSymbolLeadMode) {
            isSymbolLeadMode = false
            val symbolText = chosen.word.substringBefore("(")
            handlePhysicalEnter()
            commitTextDirectly(symbolText)
            updateComposingDisplay()
            return true
        }

        // 3. 同音字選字模式
        if (isHomophoneSelectionMode) {
            if (chosen.word.startsWith("✔")) {
                exitHomophoneSelectionMode()
            } else {
                applyHomophoneReplacement(chosen)
            }
            return true
        }

        // 4. 一般輸入候選詞選字：使用者看頂部候選列（1. 2. 3. ...）按數字鍵直接選取上屏！
        triggerHapticFeedback(HapticType.COMMIT)
        if (isCandidateGridOpen) {
            closeCandidateGrid()
        }
        selectCandidate(chosen)
        return true
    }

    /**
     * 實體鍵盤快捷鍵：Ctrl + Enter 快速送出 IM 聊天工具文字（LINE, Telegram, Discord 等）
     */
    private fun performImSendAction(): Boolean {
        if (fullZhuyinBuffer.isNotEmpty()) {
            commitCurrentSyllableToSentence(toneChar = null)
        }
        if (composingSentence.isNotEmpty()) {
            val finalWord = composingSentence.toString()
            commitPhysicalSentence(finalWord)
            composingSentence.clear()
            composingSyllables.clear()
            pinnedSentenceChars.clear()
            sentenceCursor = 0
            isSentenceSelecting = false
            updateComposingDisplay()
        }

        val ic = currentInputConnection ?: return false
        val info = currentInputEditorInfo
        val imeAction = (info?.imeOptions ?: 0) and android.view.inputmethod.EditorInfo.IME_MASK_ACTION

        if (imeAction == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
            return ic.performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEND)
        }
        if (imeAction == android.view.inputmethod.EditorInfo.IME_ACTION_GO) {
            return ic.performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_GO)
        }
        if (imeAction == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
            return ic.performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)
        }

        var handled = ic.performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEND)
        if (!handled) {
            handled = ic.performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)
        }
        if (!handled) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            handled = true
        }
        return handled
    }

    private fun handlePhysicalSpace(): Boolean {
        // 1. 若當前有注音符號：空白鍵為「一聲」，將當前音節結算成漢字進句子！
        if (fullZhuyinBuffer.isNotEmpty()) {
            commitCurrentSyllableToSentence(toneChar = null)
            return true
        }

        // 2. 若整句已有漢字：按空白鍵直接確認整句上屏！
        if (composingSentence.isNotEmpty()) {
            if (isCandidateGridOpen) {
                closeCandidateGrid()
                if (isHardwareKeyboardConnected) {
                    layoutMainFrame.visibility = View.GONE
                }
            }
            val finalWord = composingSentence.toString()
            commitPhysicalSentence(finalWord)
            composingSentence.clear()
            composingSyllables.clear()
            pinnedSentenceChars.clear()
            sentenceCursor = 0
            isSentenceSelecting = false
            updateComposingDisplay()
            return true
        }

        // 3. 句子與注音都為空：輸出半形空格
        commitTextDirectly(" ")
        return true
    }

    private fun handlePhysicalEnter(): Boolean {
        if (fullZhuyinBuffer.isNotEmpty()) {
            commitCurrentSyllableToSentence(toneChar = null)
        }
        if (composingSentence.isNotEmpty()) {
            if (isCandidateGridOpen) {
                closeCandidateGrid()
                if (isHardwareKeyboardConnected) {
                    layoutMainFrame.visibility = View.GONE
                }
            }
            val finalWord = composingSentence.toString()
            commitPhysicalSentence(finalWord)
            composingSentence.clear()
            composingSyllables.clear()
            pinnedSentenceChars.clear()
            sentenceCursor = 0
            isSentenceSelecting = false
            updateComposingDisplay()
            return true
        }
        return false
    }

    private fun handlePhysicalZhuyinKey(ch: Char): Boolean {
        lastUserTypingTime = SystemClock.uptimeMillis()
        dismissHomophonePopup()
        engine.currentContextWord = freshContextWord()

        // 1. 若按下的是聲調鍵 (ˇ ˋ ˊ ˙)：結算當前音節入句！
        if (ch in ZHUYIN_TONES) {
            if (fullZhuyinBuffer.isNotEmpty()) {
                commitCurrentSyllableToSentence(ch)
                return true
            }
            return false
        }

        // 2. 連打組詞切換：音節邊界嚴格判定（遵循教育部國語注音音節規則）
        // A. 聲母 (ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙ)：一個音節絕不可有第二個聲母！
        //    只要 buffer 內已有任何符號，新聲母必定屬於下一個字，立即以一聲結算前字！
        // B. 介母 (ㄧㄨㄩ)：若 buffer 內已有介母或韻母，新介母必定屬於下一個字！
        // C. 韻母 (ㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ)：若 buffer 內已有韻母，新韻母必定屬於下一個字！
        val needCommitPrevious = when {
            ch in ZHUYIN_INITIALS -> fullZhuyinBuffer.isNotEmpty()
            ch in "ㄧㄨㄩ" -> fullZhuyinBuffer.any { it in "ㄧㄨㄩ" || it in ZHUYIN_FINALS }
            ch in ZHUYIN_FINALS -> fullZhuyinBuffer.any { it in ZHUYIN_FINALS }
            else -> false
        }
        if (needCommitPrevious) {
            commitCurrentSyllableToSentence(toneChar = null, skipUiUpdate = true)
        }

        // 3. 將注音符號加入緩衝區
        fullZhuyinBuffer.append(ch)
        isSentenceSelecting = false
        updateComposingDisplay()
        return true
    }

    private var isPhysicalShiftPressed = false
    private var isPhysicalSelecting = false
    private var backHandledInDown = false

    /**
     * 處理返回鍵或手勢返回的階梯式關閉邏輯：
     * 1. 語音辨識中 -> 取消語音
     * 2. 子面板開啟 -> 優先關閉子面板（自建詞、候選格柵、同音字、長句游標、特殊符號盤）
     * 3. 組字中 -> 清空組字緩衝並收起鍵盤
     * 4. 軟體鍵盤顯示中 -> 收起軟體鍵盤
     * @return 若成功處理/消費返回事件則回傳 true，否則回傳 false
     */
    private fun handleBackPressed(): Boolean {
        if (voiceInputController?.isListening == true) {
            voiceInputController?.cancel()
            return true
        }
        if (isCustomWordBuilderOpen) {
            closeCustomWordBuilder()
            return true
        }
        if (isCandidateGridOpen) {
            closeCandidateGrid()
            return true
        }
        if (isHomophoneSelectionMode) {
            exitHomophoneSelectionMode()
            return true
        }
        if (isSentenceSelecting) {
            sentenceCursor = composingSentence.length
            isSentenceSelecting = false
            updateComposingDisplay()
            return true
        }
        if (::symbolPanelController.isInitialized && symbolPanelController.isVisible) {
            symbolPanelController.hideSymbolPanel()
            return true
        }
        if (fullZhuyinBuffer.isNotEmpty() || composingSentence.isNotEmpty() || engine.hasComposing()) {
            cancelComposing()
            requestHideSelf(0)
            return true
        }
        if (isInputViewShown) {
            requestHideSelf(0)
            return true
        }
        return false
    }


    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // 0. 返回鍵 (Back Key) 優先處理：嚴格遵循 Android 原生標準事件追蹤，徹底消費事件，絕不洩漏導致網頁/銀行App跳轉上一頁
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val shouldHandle = (voiceInputController?.isListening == true) ||
                    isCustomWordBuilderOpen ||
                    isCandidateGridOpen ||
                    isHomophoneSelectionMode ||
                    isSentenceSelecting ||
                    (::symbolPanelController.isInitialized && symbolPanelController.isVisible) ||
                    fullZhuyinBuffer.isNotEmpty() ||
                    composingSentence.isNotEmpty() ||
                    engine.hasComposing() ||
                    isInputViewShown

            if (shouldHandle) {
                event.startTracking()
                backHandledInDown = true
                return true
            }
            backHandledInDown = false
            return super.onKeyDown(keyCode, event)
        }

        // 收到實體鍵盤事件時，確保標記為已連接並折疊面板保留操作視野
        // 系統控制鍵、音量鍵、媒體鍵等一律直接放行，絕不喚醒輸入法
        if (KeyEvent.isModifierKey(keyCode) && keyCode != KeyEvent.KEYCODE_SHIFT_LEFT && keyCode != KeyEvent.KEYCODE_SHIFT_RIGHT) {
            return super.onKeyDown(keyCode, event)
        }
        val isSystemOrMediaKey = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MUTE,
            KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_CAMERA,
            KeyEvent.KEYCODE_CALL, KeyEvent.KEYCODE_ENDCALL, KeyEvent.KEYCODE_BRIGHTNESS_UP,
            KeyEvent.KEYCODE_BRIGHTNESS_DOWN, KeyEvent.KEYCODE_APP_SWITCH, KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_WAKEUP, KeyEvent.KEYCODE_SLEEP -> true
            else -> false
        }
        if (isSystemOrMediaKey) {
            return super.onKeyDown(keyCode, event)
        }

        // 僅當按鍵為文字輸入鍵、注音鍵、功能編輯鍵時才作為外接打字喚起輸入法
        val isTypingKey = event.isPrintingKey ||
                keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 ||
                keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 ||
                keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL ||
                keyCode == KeyEvent.KEYCODE_SPACE || keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER || keyCode == KeyEvent.KEYCODE_TAB ||
                keyCode == KeyEvent.KEYCODE_GRAVE || keyCode == KeyEvent.KEYCODE_ESCAPE ||
                keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT ||
                keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT ||
                DAQIAN_KEY_MAP.containsKey(keyCode)

        if (!isHardwareKeyboardConnected && isTypingKey) {
            isHardwareKeyboardConnected = true
            updateHardwareKeyboardState()
        }
        if (!isInputViewShown && isTypingKey) {
            requestShowSelf(0)
        }

        // 1. Shift 鍵按下標記
        if (keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT) {
            isPhysicalShiftPressed = true
            return true
        }

        // 2. 實體鍵盤快捷鍵：Ctrl + Space 瞬間切換中英文（Windows / Mac 經典外接鍵盤體驗）
        if (event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_SPACE && !event.isAltPressed) {
            isPhysicalShiftPressed = false
            if (currentMode == KeyboardMode.ZHUYIN || currentMode == KeyboardMode.ZHUYIN_FULL) {
                lastChineseMode = currentMode
                currentMode = KeyboardMode.ENGLISH_QWERTY
            } else if (currentMode == KeyboardMode.ENGLISH_QWERTY) {
                currentMode = lastChineseMode
            } else {
                currentMode = KeyboardMode.ZHUYIN
            }
            updateKeyboardModeUI()
            return true
        }

        // 快捷鍵：Ctrl + Enter 快速送出 IM 聊天工具文字（LINE, Telegram, Discord, Messenger 等）
        if (event.isCtrlPressed && (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            isPhysicalShiftPressed = false
            return performImSendAction()
        }

        // 3. 其他修飾組合鍵（如 Ctrl+C, Ctrl+V, Alt+Tab, Meta 等）直接放行交由系統處理
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
            isPhysicalShiftPressed = false
            return super.onKeyDown(keyCode, event)
        }

        // 4. 英文模式下：實體鍵盤直接輸出字元
        if (currentMode == KeyboardMode.ENGLISH_QWERTY) {
            if (keyCode != KeyEvent.KEYCODE_SHIFT_LEFT && keyCode != KeyEvent.KEYCODE_SHIFT_RIGHT) {
                isPhysicalShiftPressed = false
            }
            return super.onKeyDown(keyCode, event)
        }

        // 5. 注音模式下的實體鍵盤處理
        if (currentMode == KeyboardMode.ZHUYIN || currentMode == KeyboardMode.ZHUYIN_FULL) {
            // 微軟新注音經典快速符號前導鍵 (`) 模式處理
            if (isSymbolLeadMode) {
                if (keyCode == KeyEvent.KEYCODE_ESCAPE || keyCode == KeyEvent.KEYCODE_DEL) {
                    isSymbolLeadMode = false
                    updateComposingDisplay()
                    return true
                }
                val symbol = when (keyCode) {
                    KeyEvent.KEYCODE_COMMA -> if (event.isShiftPressed) "《" else "，"
                    KeyEvent.KEYCODE_PERIOD -> if (event.isShiftPressed) "》" else "。"
                    KeyEvent.KEYCODE_SLASH -> "？"
                    KeyEvent.KEYCODE_1 -> "！"
                    KeyEvent.KEYCODE_SEMICOLON -> if (event.isShiftPressed) "：" else "；"
                    KeyEvent.KEYCODE_APOSTROPHE -> if (event.isShiftPressed) "”" else "’"
                    KeyEvent.KEYCODE_LEFT_BRACKET -> if (event.isShiftPressed) "『" else "「"
                    KeyEvent.KEYCODE_RIGHT_BRACKET -> if (event.isShiftPressed) "』" else "」"
                    KeyEvent.KEYCODE_BACKSLASH -> if (event.isShiftPressed) "｜" else "、"
                    KeyEvent.KEYCODE_MINUS -> if (event.isShiftPressed) "——" else "—"
                    KeyEvent.KEYCODE_EQUALS -> if (event.isShiftPressed) "＋" else "＝"
                    KeyEvent.KEYCODE_GRAVE -> "～"
                    KeyEvent.KEYCODE_9 -> "（"
                    KeyEvent.KEYCODE_0 -> "）"
                    KeyEvent.KEYCODE_2 -> if (event.isShiftPressed) "＠" else null
                    KeyEvent.KEYCODE_3 -> if (event.isShiftPressed) "＃" else null
                    KeyEvent.KEYCODE_4 -> if (event.isShiftPressed) "＄" else null
                    KeyEvent.KEYCODE_5 -> if (event.isShiftPressed) "％" else null
                    KeyEvent.KEYCODE_6 -> if (event.isShiftPressed) "…" else null
                    KeyEvent.KEYCODE_7 -> if (event.isShiftPressed) "＆" else null
                    KeyEvent.KEYCODE_8 -> if (event.isShiftPressed) "＊" else null
                    else -> null
                }
                isSymbolLeadMode = false
                if (symbol != null) {
                    handlePhysicalEnter()
                    commitTextDirectly(symbol)
                    updateComposingDisplay()
                    return true
                }
                updateComposingDisplay()
            } else if (!event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed && keyCode == KeyEvent.KEYCODE_GRAVE) {
                // 按下 ` 進入快速符號前導模式
                isSymbolLeadMode = true
                updateCandidateBar(emptyList())
                return true
            }

            // Shift + Space 經典快捷鍵：輸出全形空格（公文、排版極高頻）
            if (event.isShiftPressed && keyCode == KeyEvent.KEYCODE_SPACE) {
                isPhysicalShiftPressed = false
                commitTextDirectly("　")
                return true
            }

            // Shift 常用全形中文標點符號映射 (，。？！：『』、～（）)
            if (event.isShiftPressed && keyCode != KeyEvent.KEYCODE_SHIFT_LEFT && keyCode != KeyEvent.KEYCODE_SHIFT_RIGHT) {
                isPhysicalShiftPressed = false
                val shiftPunctuation = when (keyCode) {
                    KeyEvent.KEYCODE_COMMA -> "，"
                    KeyEvent.KEYCODE_PERIOD -> "。"
                    KeyEvent.KEYCODE_SLASH -> "？"
                    KeyEvent.KEYCODE_SEMICOLON -> "："
                    KeyEvent.KEYCODE_1 -> "！"
                    KeyEvent.KEYCODE_LEFT_BRACKET -> "『"
                    KeyEvent.KEYCODE_RIGHT_BRACKET -> "』"
                    KeyEvent.KEYCODE_BACKSLASH -> "、"
                    KeyEvent.KEYCODE_GRAVE -> "～"
                    KeyEvent.KEYCODE_9 -> "（"
                    KeyEvent.KEYCODE_0 -> "）"
                    else -> null
                }
                if (shiftPunctuation != null) {
                    handlePhysicalEnter()
                    commitTextDirectly(shiftPunctuation)
                    return true
                }
                return super.onKeyDown(keyCode, event)
            }

            // 經典全形直角引號直出 [ -> 「 , ] -> 」
            if (!event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed) {
                if (keyCode == KeyEvent.KEYCODE_LEFT_BRACKET) {
                    commitTextDirectly("「")
                    return true
                } else if (keyCode == KeyEvent.KEYCODE_RIGHT_BRACKET) {
                    commitTextDirectly("」")
                    return true
                }
            }

            // Escape 鍵
            if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
                if (isCandidateGridOpen) {
                    closeCandidateGrid()
                    if (isHardwareKeyboardConnected) {
                        layoutMainFrame.visibility = View.GONE
                    }
                    return true
                }
                if (isSentenceSelecting) {
                    sentenceCursor = composingSentence.length
                    isSentenceSelecting = false
                    updateComposingDisplay()
                    return true
                }
                if (fullZhuyinBuffer.isNotEmpty() || composingSentence.isNotEmpty()) {
                    cancelComposing()
                    return true
                }
            }

            // Backspace 刪除（拼音刪拼音，句子刪前字，句子空了直接刪除輸入框前面的字）
            if (keyCode == KeyEvent.KEYCODE_DEL) {
                return handlePhysicalBackspace()
            }

            // Space 空白鍵（拼音為一聲結算，整句為上屏，空為空格）
            if (keyCode == KeyEvent.KEYCODE_SPACE) {
                return handlePhysicalSpace()
            }

            // Enter 確認鍵
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                if (handlePhysicalEnter()) return true
                return super.onKeyDown(keyCode, event)
            }

            // 方向鍵左 (←)：游標回退選前面修改！
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                if (handlePhysicalDpadLeft()) return true
            }

            // 方向鍵右 (→)
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (handlePhysicalDpadRight()) return true
            }

            // 方向鍵下 (↓) 或 PageDown：展開/向下翻頁候選字面板！
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_PAGE_DOWN) {
                if (handlePhysicalDpadDown()) return true
            }

            // 方向鍵上 (↑) 或 PageUp：向上翻頁/收合候選字面板！
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_PAGE_UP) {
                if (handlePhysicalDpadUp()) return true
            }

            // 數字鍵選字：比照 PIME / 微軟新注音標準行為
            // 只有在用方向鍵叫出修改 (isSentenceSelecting)、候選格柵展開 (isCandidateGridOpen)、
            // 同音字模式 (isHomophoneSelectionMode) 或符號引導 (isSymbolLeadMode) 時，數字鍵 1~9 才作為選字鍵！
            // 平常打字輸入時，主鍵盤 1~9 100% 作為大千注音（1:ㄅ, 2:ㄉ, 3:ˇ, 4:ˋ, 5:ㄓ, 6:ˊ, 7:˙, 8:ㄚ, 9:ㄞ, 0:ㄢ），絕不攔截打字！
            val isSelectingState = isSentenceSelecting ||
                    isCandidateGridOpen ||
                    isHomophoneSelectionMode ||
                    isSymbolLeadMode

            val isNumpad = keyCode in KeyEvent.KEYCODE_NUMPAD_1..KeyEvent.KEYCODE_NUMPAD_9
            val isMainDigit = keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9
            if ((isNumpad || isSelectingState) && (isMainDigit || isNumpad)) {
                val num = if (isNumpad) keyCode - KeyEvent.KEYCODE_NUMPAD_1 + 1 else keyCode - KeyEvent.KEYCODE_1 + 1
                if (handlePhysicalNumberSelect(num)) return true
            }

            // 大千注音按鍵映射輸入（外接實體鍵盤統一由新酷音/大千管線處理）
            val zhuyinChar = DAQIAN_KEY_MAP[keyCode]
            if (zhuyinChar != null) {
                return handlePhysicalZhuyinKey(zhuyinChar)
            }
        }

        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val handledInDown = backHandledInDown
            backHandledInDown = false

            if ((event.isTracking && !event.isCanceled) || handledInDown || isInputViewShown) {
                handleBackPressed()
                return true
            }
        }
        // Shift 單按一秒切換中英文（PC 經典體驗，支援 9 鍵與 41 鍵全鍵盤）
        if (keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT) {
            if (isPhysicalShiftPressed && !event.isCanceled) {
                if (currentMode == KeyboardMode.ZHUYIN || currentMode == KeyboardMode.ZHUYIN_FULL) {
                    lastChineseMode = currentMode
                    currentMode = KeyboardMode.ENGLISH_QWERTY
                } else if (currentMode == KeyboardMode.ENGLISH_QWERTY) {
                    currentMode = lastChineseMode
                }
                engine.clear()
                fullZhuyinBuffer.clear()
                currentInputConnection?.finishComposingText()
                refreshUI(emptyList())
                updateKeyboardModeUI()
            }
            isPhysicalShiftPressed = false
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        try {
            voiceInputController?.cancel()
        } catch (_: Exception) {}
        layoutVoiceIndicator?.visibility = View.GONE
        dismissHomophonePopup()
        if (isCustomWordBuilderOpen) {
            closeCustomWordBuilder()
        }
        if (isHomophoneSelectionMode) {
            isHomophoneSelectionMode = false
            homophoneCharIndex = -1
        }
        isRepeatingBackspace = false
        repeatHandler.removeCallbacks(backspaceRunnable)
        if (::engine.isInitialized) {
            engine.clear()
        }
        lastCommittedWord = null
        clearCandidateBar()
        currentInputConnection?.finishComposingText()
    }

    override fun onFinishInput() {
        super.onFinishInput()
        currentInputConnection?.finishComposingText()
        if (isCustomWordBuilderOpen) {
            closeCustomWordBuilder()
        }
        if (::engine.isInitialized) {
            engine.clear()
        }
        fullZhuyinBuffer.clear()
        customComposingWord = null
        isHomophoneSelectionMode = false
        homophoneCharIndex = -1
        lastComposingStart = -1
        lastComposingEnd = -1
    }
}
