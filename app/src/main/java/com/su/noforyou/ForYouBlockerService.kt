package com.su.noforyou

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps X on "Following". While the X app is in front:
 *  - black screen (option): over the middle of the screen while the "For you" page is showing, and for a set time after X opens
 *  - redirect (option): taps "Following" a set time after X opens, and again a set time after you land on "For you"
 * "For you" is showing when its tab is the wider of the two tabs (the active tab carries the little dropdown arrow).
 *  - lists: with extra list tabs next to For you / Following, the black screen only comes when For you itself is the active tab
 *  - notifications: when X is opened from a notification nothing is covered for a few seconds; if X lands on the home page, the Notifications tab is tapped (option)
 * Nothing is stored or sent anywhere.
 */
class ForYouBlockerService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var pending = false
    private var overlay: View? = null
    private var overlayBounds = Rect()

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) { unlockAt = System.currentTimeMillis(); return }      // unlocked: the lock screen is not a notification
            xClosed()      // locked: next time X shows counts as a fresh open
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_USER_PRESENT) })
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        try { unregisterReceiver(screenOff) } catch (e: Exception) { /* not registered */ }
        return super.onUnbind(intent)
    }

    // ---- settings (changed in the app)
    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)
    private fun black() = prefs().getBoolean(KEY_BLACK, true)
    private fun redirectOn() = prefs().getBoolean(KEY_REDIRECT, true)
    private fun blockAll() = prefs().getBoolean(KEY_BLOCK_ALL, false)
    private fun feedbackOn() = prefs().getBoolean(KEY_FEEDBACK, true)
    private fun blockFollowing() = prefs().getBoolean(KEY_BLOCK_FOLLOWING, true)
    private fun notifGo() = prefs().getBoolean(KEY_NOTIF_GO, true)
    private fun enabled() = black() || redirectOn() || blockAll()
    private fun openMs() = prefs().getInt(KEY_OPEN_SECONDS, DEFAULT_OPEN_SECONDS) * 1000L
    private fun backMs() = prefs().getInt(KEY_BACK_SECONDS, DEFAULT_BACK_SECONDS) * 1000L

    // ---- the black screen over the middle of X (profile / X logo row and bottom menu stay visible)
    private val startParams = ArrayList<WindowManager.LayoutParams>()
    private val startCovers = ArrayList<View>()      // the black screen is two panels: the tab row's left half, and everything under the tab row
    private val hideStartCover = Runnable { removeStartCover() }

    private fun addCover(wm: WindowManager, x: Int, y: Int, width: Int, height: Int) {
        val params = WindowManager.LayoutParams(
            width, height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
        val v = View(this).apply {
            setBackgroundColor(Color.BLACK)
            // the page under the black cannot be scrolled or tapped; a swipe from right to left moves on to Following
            var downX = 0f; var downY = 0f
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY }
                    android.view.MotionEvent.ACTION_UP -> {
                        val dx = e.rawX - downX
                        val dy = e.rawY - downY
                        if (dx < -resources.displayMetrics.density * 60 && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                            log(trace, "swipe left on the black: going to Following")
                            redirectNow(System.currentTimeMillis())
                        }
                    }
                }
                true
            }
        }
        wm.addView(v, params)
        startCovers.add(v)
        startParams.add(params)
    }

    /** Touches are caught only while the tab row is on screen. If the header has scrolled away they pass through, so you can scroll back up. */
    private fun setCoversTouchable(on: Boolean) {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        for (i in startCovers.indices) {
            val p = startParams[i]
            val flags = if (on) p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            else p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            if (flags != p.flags) {
                p.flags = flags
                wm.updateViewLayout(startCovers[i], p)
            }
        }
    }

    private fun showStartCover() {
        if (startCovers.isNotEmpty()) return
        log(trace, "BLACK ON  (verdict=$lastJudge)")
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val size = if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds else Rect(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        val top = (size.height() * COVER_TOP).toInt()
        val tabRowBottom = (size.height() * TAB_ROW_BOTTOM).toInt()
        val bottom = (size.height() * COVER_BOTTOM).toInt()
        // black over the middle only (profile / X logo row and bottom menu stay visible); the right half of the tab row stays free for "Following"
        addCover(wm, 0, top, (size.width() * LEFT_SHARE).toInt(), tabRowBottom - top)
        addCover(wm, 0, tabRowBottom, WindowManager.LayoutParams.MATCH_PARENT, bottom - tabRowBottom)
        raiseFeedback()
    }

    private fun removeStartCover() {
        handler.removeCallbacks(hideStartCover)
        if (startCovers.isNotEmpty()) log(trace, "BLACK OFF")
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        for (v in startCovers) wm.removeView(v)
        startCovers.clear()
        startParams.clear()
    }

    // ---- "block the whole app": everything black as long as X is on screen (the system buttons stay usable)
    private var blockCover: View? = null

    private fun showBlockAll() {
        if (blockCover != null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        var h = resources.displayMetrics.heightPixels
        if (Build.VERSION.SDK_INT >= 30) {
            val m = wm.currentWindowMetrics
            h = m.bounds.height() - m.windowInsets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, h,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE
        ).apply { gravity = Gravity.TOP or Gravity.START }
        val v = View(this).apply {
            setBackgroundColor(Color.BLACK)
            setOnTouchListener { _, _ -> true }
        }
        wm.addView(v, params)
        blockCover = v
        raiseFeedback()
    }

    private fun removeBlockAll() {
        val v = blockCover ?: return
        (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v)
        blockCover = null
    }

    /** The black is on a short lease: every check that still wants it renews it, so if checks ever stop it disappears by itself. */
    private fun coverNow(want: Boolean) {
        if (want) {
            showStartCover()
            handler.removeCallbacks(hideStartCover)
            handler.postDelayed(hideStartCover, COVER_LEASE_MS)
        } else removeStartCover()
    }

    // ---- feedback buttons: tell the service when the black is right or wrong; every tap saves a snapshot for the report
    private var feedback: View? = null
    private val trace = ArrayDeque<String>()      // what the service decided, newest last
    private val evlog = ArrayDeque<String>()      // window / scroll events, newest last
    private var lastTraceKey = ""
    private var lastScrollLog = 0L

    private fun ts(): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
    private fun log(dq: ArrayDeque<String>, line: String) {
        dq.addLast("${ts()} $line")
        while (dq.size > 40) dq.removeFirst()
    }

    private fun showFeedback() {
        if (feedback != null || !feedbackOn()) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val d = resources.displayMetrics.density
        fun btn(text: String, color: Int, label: String) = Button(this).apply {
            this.text = text
            textSize = 10f
            setTextColor(Color.WHITE)
            setBackgroundColor(color)
            setPadding((6 * d).toInt(), (2 * d).toInt(), (6 * d).toInt(), (2 * d).toInt())
            minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
            setOnClickListener { recordFeedback(label) }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(btn("BLACK\nhere", 0xCC1B7F2A.toInt(), "BLACK belongs here"))
            addView(btn("NO black\nhere", 0xCCB3261E.toInt(), "NO black belongs here"))
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        wm.addView(box, params)
        feedback = box
    }

    /** Newest window is on top: after a black cover is added the buttons are added again so they stay above it. */
    private fun raiseFeedback() {
        removeFeedback()
        if (inX) showFeedback()
    }

    private fun removeFeedback() {
        val v = feedback ?: return
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) } catch (e: Exception) { /* gone already */ }
        feedback = null
    }

    /** Snapshot: what the service believes + everything X exposes on screen (with positions), appended to a file the app can copy. */
    private fun recordFeedback(label: String) {
        val sb = StringBuilder()
        val now = System.currentTimeMillis()
        val m = resources.displayMetrics
        sb.append("===== ${ts()}  BUTTON: $label =====\n")
        @Suppress("DEPRECATION") val buildNo = packageManager.getPackageInfo(packageName, 0).versionCode
        sb.append("BUILD NUMBER=$buildNo (compare with Installed build in the app) screen=${m.widthPixels}x${m.heightPixels}\n")
        val wantsBlack = label.startsWith("BLACK")
        val isBlack = startCovers.isNotEmpty()
        sb.append("RESULT: ${if (wantsBlack == isBlack) "service was RIGHT" else if (isBlack) "service WRONG: black was shown but should not be" else "service WRONG: black was missing but should be shown"}\n")
        sb.append("black on screen NOW: $isBlack")
        startCovers.indices.forEach { i -> val p = startParams[i]; sb.append("  panel$i@x=${p.x},y=${p.y},w=${p.width},h=${p.height}") }
        sb.append("\nsmall box over tab: ${overlay != null} ${overlayBounds.toShortString()}\n")
        sb.append("inX=$inX opening=${now < openUntil} sinceOpen=${now - openedAt}ms notifPhase=${now < notifUntil} holdOff=${now < holdOffUntil} redirectIn=${if (redirectAt == 0L) "-" else (redirectAt - now).toString() + "ms"}\n")
        sb.append("opened: $lastOpen | verdict: $lastJudge | settings: black=${black()} redirect=${redirectOn()} blockFollowing=${blockFollowing()} open=${openMs()}ms back=${backMs()}ms\n")
        sb.append("--- what the service decided (oldest first)\n").append(trace.joinToString("\n")).append("\n")
        sb.append("--- window / scroll events (oldest first)\n").append(evlog.joinToString("\n")).append("\n")
        val root = rootInActiveWindow
        sb.append("--- screen tree of ${root?.packageName ?: "(none)"}\n")
        if (root != null) {
            var count = 0
            fun walk(n: AccessibilityNodeInfo?, depth: Int) {
                if (n == null || count >= 260) return
                val t = n.text?.toString()?.take(40); val d = n.contentDescription?.toString()?.take(40)
                val id = n.viewIdResourceName?.substringAfter(":id/")
                if (!t.isNullOrBlank() || !d.isNullOrBlank() || id != null || n.isScrollable) {
                    count++
                    val b = Rect().also { n.getBoundsInScreen(it) }
                    sb.append(" ".repeat(minOf(depth, 12))).append(n.className?.toString()?.substringAfterLast('.'))
                        .append(" id=").append(id ?: "-").append(" t='").append(t ?: "").append("' d='").append(d ?: "")
                        .append("' ").append(b.toShortString()).append(if (n.isVisibleToUser) "" else " HIDDEN")
                        .append(if (n.isScrollable) " SCROLLABLE" else "").append(if (n.isSelected) " SELECTED" else "").append('\n')
                }
                for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
            }
            walk(root, 0)
        }
        sb.append('\n')
        try {
            val f = File(filesDir, FEEDBACK_FILE)
            f.appendText(sb.toString())
            if (f.length() > FEEDBACK_MAX_BYTES) f.writeText(f.readText().takeLast((FEEDBACK_MAX_BYTES * 3 / 4).toInt()))
            Toast.makeText(this, "Saved (${f.readText().split("=====").size / 2} in log)", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Could not save: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ---- when to do what
    private var inX = false
    private var tabTopMax = 0
    private var openedAt = 0L
    private var openUntil = 0L              // X was just opened: until then the page counts as "For you"
    private var openRedirectPending = false
    private var redirectAt = 0L             // when to tap Following (0 = nothing planned)
    private var holdOffUntil = 0L           // just after our tap: leave the cover as it is while the page switches
    // opened from a notification: nothing is covered or redirected until [notifUntil]; the Notifications tab is tapped once the home page has been showing for a moment
    private var sysUiAt = 0L                // last window change of the system UI (notification shade, heads-up banner)
    private var otherAppAt = 0L             // last window change of any other app (launcher, ...)
    private var xNotifAt = 0L               // X posted a notification
    private var unlockAt = 0L
    private var notifUntil = 0L
    private var notifTapped = false
    private var notifScrollTries = 0         // how often we scrolled the Notifications page up after landing on it
    private var notifScrollAt = 0L
    private var tabRowSince = 0L
    private var judgeKind = 0               // set by the tab check: 1 = For you is active, 2 = Following is active, 0 = something else
    private var lastKind = 0
    private var lastTab: Boolean? = null     // last known active tab on Home: true = For you, false = another tab

    private val process = Runnable {
        pending = false
        update()
    }
    private val openEnd = Runnable { update() }
    private val closeCheck = Runnable {
        val r = rootInActiveWindow
        if (inX && (r == null || r.packageName != X_PACKAGE)) xClosed()
    }

    /** Windows that can appear on top of X without X being left (our own covers, the status bar, the keyboard). */
    private fun isIgnored(pkg: String) =
        pkg == packageName || pkg.startsWith("com.android.systemui") || pkg == "android" ||
            pkg.contains("inputmethod") || pkg.contains("honeyboard")

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        eventCount++
        val e = event ?: return
        val pkg = e.packageName?.toString()
        val nowE = System.currentTimeMillis()
        if (e.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && pkg == X_PACKAGE) xNotifAt = nowE
        if (pkg != null && e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (pkg.startsWith("com.android.systemui")) sysUiAt = nowE
            else if (pkg != X_PACKAGE && !isIgnored(pkg)) otherAppAt = nowE
        }
        if (pkg != null && e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) log(evlog, "WINDOW $pkg ${e.className?.toString()?.substringAfterLast('.')}")
        if (e.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && nowE - lastScrollLog > 700) {
            lastScrollLog = nowE
            log(evlog, "SCROLL ${e.className?.toString()?.substringAfterLast('.')} x=${e.scrollX} y=${e.scrollY}")
        }
        if (pkg != null && e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !isIgnored(pkg)) {
            lastEventPackage = pkg
            if (pkg == X_PACKAGE) {
                if (!inX) xOpened()
            } else if (inX) {
                handler.removeCallbacks(closeCheck)
                handler.postDelayed(closeCheck, 500)      // a short-lived window of another app (drawer, share sheet, ...) is not leaving X
            }
        }
        if (pending) return
        pending = true
        handler.postDelayed(process, DEBOUNCE_MS)
    }

    /** X came to the front: black screen (if on) for the set time, then the redirect (if on). */
    private fun xOpened() {
        if (!enabled()) return
        inX = true
        showFeedback()
        if (blockAll()) {      // block everything: black straight away, nothing else to do
            showBlockAll()
            return
        }
        openedAt = System.currentTimeMillis()
        // opened by tapping a notification (from the shade or a banner, not from the launcher or the lock screen)?
        val viaShade = sysUiAt > otherAppAt && openedAt - sysUiAt < SHADE_WINDOW_MS && openedAt - unlockAt > UNLOCK_QUIET_MS
        val viaBanner = xNotifAt > otherAppAt && openedAt - xNotifAt < BANNER_WINDOW_MS
        notifTapped = false
        notifScrollTries = 0
        tabRowSince = 0L
        lastTab = null; lastKind = 0
        val viaLock = unlockAt > otherAppAt && openedAt - unlockAt < LOCK_WINDOW_MS      // unlocked straight into X: tapped on the lock screen
        if (viaShade || viaBanner || viaLock) {
            lastOpen = if (viaShade) "from a notification (shade)" else if (viaBanner) "from a notification (banner)" else "from a notification (lock screen)"
            notifUntil = openedAt + NOTIF_WINDOW_MS
            openUntil = 0L
            openRedirectPending = false
            redirectAt = 0L
            holdOffUntil = 0L
            handler.postDelayed(openEnd, NOTIF_SETTLE_MS + 100)
            return
        }
        lastOpen = "normal"
        notifUntil = 0L
        openUntil = openedAt + openMs()
        openRedirectPending = true
        redirectAt = 0L
        holdOffUntil = 0L
        // no black screen yet: if X opens straight on Following nothing is needed, update() decides once it can read the tabs
        handler.postDelayed(openEnd, openMs() + 50)      // look again when the opening time is over
    }

    private fun xClosed() {
        inX = false
        tabTopMax = 0
        openUntil = 0L
        notifUntil = 0L
        tabRowSince = 0L
        lastTab = null; lastKind = 0
        openRedirectPending = false
        redirectAt = 0L
        handler.removeCallbacks(openEnd)
        handler.removeCallbacks(closeCheck)
        removeStartCover()
        removeOverlay()
        removeBlockAll()
        removeFeedback()
    }

    override fun onInterrupt() = removeOverlay()

    override fun onDestroy() {
        handler.removeCallbacks(process)
        handler.removeCallbacks(openEnd)
        removeOverlay()
        removeStartCover()
        removeBlockAll()
        removeFeedback()
        super.onDestroy()
    }

    private fun update() {
        if (!enabled()) {      // everything off in the app
            removeOverlay()
            removeStartCover()
            removeBlockAll()
            removeFeedback()
            return
        }
        if (blockAll()) {      // the whole app is black while X is on screen; the other options do not apply
            val r = rootInActiveWindow
            lastPackage = r?.packageName?.toString() ?: "(no window)"
            if (r != null && r.packageName == X_PACKAGE) showBlockAll() else if (!inX) removeBlockAll()
            removeOverlay()
            removeStartCover()
            return
        }
        removeBlockAll()      // switched off again
        val now = System.currentTimeMillis()
        val opening = now < openUntil
        val root = rootInActiveWindow
        lastPackage = root?.packageName?.toString() ?: "(no window)"
        if (root == null || root.packageName != X_PACKAGE) {
            removeOverlay()
            tabTopMax = 0
            if (inX) showFeedback()
            if (inX && now >= holdOffUntil) coverNow(black() && opening && now - openedAt >= OPEN_GRACE_MS)      // cannot read X yet: after a short grace time assume the worst
            if ((opening || startCovers.isNotEmpty() || overlay != null) && !pending) { pending = true; handler.postDelayed(process, RECHECK_MS) }
            return
        }
        showFeedback()
        // which page is it? X names its pages internally (scaffold_home_tabbed = Home; NotificationTabbed, PostDetail, ... = anything else)
        val ids = pageIds(root)
        val idsKnown = "MainLanding" in ids
        val onHome = "scaffold_home_tabbed" in ids
        val forYouNode = FOR_YOU.firstNotNullOfOrNull { n -> findTab(root, n)?.let { n to it } }
        val forYou = forYouNode?.second
        val bounds = forYou?.let { n -> Rect().also { n.getBoundsInScreen(it) } }
        val followingHit = bounds?.let { row ->
            FOLLOWING.firstNotNullOfOrNull { n -> findFollowingInRow(root, n, row)?.let { n to it } }
        }
        val followingBounds = followingHit?.second?.let { n -> Rect().also { n.getBoundsInScreen(it) } }
        val forYouText = if (bounds != null && forYouNode != null) textBoundsIn(root, forYouNode.first, bounds) else null
        val followingText = if (followingBounds != null && followingHit != null) textBoundsIn(root, followingHit.first, followingBounds) else null
        // "For you" is the page showing when its tab is the active one, Following when that one is; null = cannot tell
        judgeKind = 0
        val liveShowing: Boolean? = when {
            idsKnown && !onHome -> false.also { lastJudge = "not the Home page (${ids.filter { it != "MainLanding" }.take(2).joinToString()})" }
            forYou != null && forYou.isSelected -> true.also { lastJudge = "selected flag"; judgeKind = 1 }
            followingHit?.second?.isSelected == true -> false.also { lastJudge = "selected flag"; judgeKind = 2 }
            // the home tab row is there (its "Add tab" button) but For you / Following are not in it: a list is showing
            forYou == null && ADD_TAB.any { findNodes(root, it, onlyVisible = false).isNotEmpty() } -> false.also { lastJudge = "list page (tab row without For you)" }
            // the tab row is scrolled to a list (For you / Following partly or fully off screen): not the For you page
            bounds != null && followingBounds != null &&
                (bounds.left < 0 || followingBounds.right > resources.displayMetrics.widthPixels) -> false.also { lastJudge = "tab row scrolled away (a list is showing)" }
            else -> judge(bounds, forYouText, followingBounds, followingText)
        }
        // memory: the tab row disappears when the header scrolls away, but the active tab cannot change meanwhile
        val tabRowSeen = bounds != null || followingBounds != null
        if (idsKnown && !onHome) { lastTab = null; lastKind = 0 }      // left the Home page: forget
        else if (liveShowing != null && (tabRowSeen || lastTab == null)) { lastTab = liveShowing; lastKind = judgeKind }
        val forYouShowing: Boolean? =
            if (liveShowing == null && !tabRowSeen && onHome && lastTab != null) lastTab.also { lastJudge = "remembered (header scrolled away): ${if (it == true) "For you" else "other tab"}" }
            else liveShowing
        val remembered = liveShowing == null && !tabRowSeen && onHome && lastTab != null
        val followingNow = if (remembered) lastKind == 2 else judgeKind == 2
        // the pages we black out and redirect away from: For you, and (option) Following too
        val blocked: Boolean? = if (blockFollowing() && forYouShowing == false && followingNow) true.also { lastJudge = "Following (blocked too): $lastJudge" } else forYouShowing
        if (now - lastDumpAt > DUMP_EVERY_MS) {      // keep a readable copy of what X shows, for the in-app report
            lastDumpAt = now
            lastReport = "For you tab found: ${forYou != null}\n" +
                "Tab widths: For you=${bounds?.width()} (text ${forYouText?.width()}) Following=${followingBounds?.width()} (text ${followingText?.width()}); verdict: $lastJudge\n" +
                "X was opened: $lastOpen\n" +
                "For you page showing: ${forYouShowing ?: "unknown"}\n\n" +
                "NODES MENTIONING For you / Following:\n" + scanTabs(root) + "\nALL TEXT ON SCREEN:\n" + dump(root)
        }

        // the tab row is fully on screen (not scrolled away): only then can we tap Following, and only then the black catches touches
        val headerOn = followingBounds != null && followingBounds.top >= 0

        val pageName = ids.filter { it.isNotEmpty() && it[0].isUpperCase() || it.startsWith("scaffold") }.joinToString("+").ifEmpty { "?" }
        val traceKey = "$pageName|$forYouShowing|$blocked|$lastJudge|${now < openUntil}|${now < notifUntil}|${bounds != null}|${followingBounds != null}"
        if (traceKey != lastTraceKey) {
            lastTraceKey = traceKey
            log(trace, "state: page=$pageName forYou=${forYouShowing ?: "unknown"} blocked=${blocked ?: "unknown"} judge=[$lastJudge] opening=${now < openUntil} notif=${now < notifUntil} tabs=${bounds != null}/${followingBounds != null}")
        }

        // opened from a notification: leave X alone for a few seconds; if it lands on the home page, go to the Notifications tab (option)
        if (now < notifUntil) {
            removeStartCover()
            removeOverlay()
            val rowSeen = onHome || (bounds != null && followingBounds != null)      // the Home page is up
            if (!rowSeen) tabRowSince = 0L else if (tabRowSince == 0L) tabRowSince = now
            if (rowSeen && notifGo() && !notifTapped && now - tabRowSince >= NOTIF_SETTLE_MS) {
                notifTapped = true
                tapNotifications()
                notifUntil = now + AFTER_NOTIF_TAP_MS
            }
            // on the Notifications page (landed there by itself or after our tap): scroll it to the very top
            if ("NotificationTabbed" in ids && notifGo() && notifScrollTries < NOTIF_SCROLL_MAX && now - notifScrollAt >= NOTIF_SCROLL_GAP_MS) {
                notifScrollAt = now
                if (scrollToTop(root)) {
                    notifScrollTries++
                    notifUntil = maxOf(notifUntil, now + AFTER_NOTIF_TAP_MS)
                } else notifScrollTries = NOTIF_SCROLL_MAX
            }
            if (!pending) { pending = true; handler.postDelayed(process, RECHECK_MS) }
            return
        }

        // black screen: only while the For you page is showing (or, just after X opened, while we cannot tell yet)
        if (blocked == false) openRedirectPending = false      // X opened straight on a page that is not blocked: nothing to do
        if (now >= holdOffUntil) coverNow(black() && (blocked == true || (opening && blocked == null && now - openedAt >= OPEN_GRACE_MS)))

        setCoversTouchable(headerOn)
        if (forYouShowing == true && bounds != null) fitTabCover(bounds, followingBounds)      // only the For you tab itself is hidden, Following and the lists stay visible

        // redirect
        if (redirectOn()) {
            if (openRedirectPending && !opening) {      // the opening time is over
                if (blocked == false) openRedirectPending = false
                else if (headerOn) {
                    openRedirectPending = false
                    redirectNow(now)
                }
            } else if (!opening) {
                if (blocked == true && redirectAt == 0L && now >= holdOffUntil) redirectAt = now + backMs()      // landed on a blocked page
                if (blocked == false) redirectAt = 0L
                if (redirectAt != 0L && now >= redirectAt && headerOn) redirectNow(now)
            }
        } else {
            openRedirectPending = false
        }

        // small black box over the "For you" tab: only while the For you page is showing and the header is in its default position
        if (bounds != null && bounds.top > tabTopMax) tabTopMax = bounds.top
        if (bounds == null || forYouShowing != true || bounds.top < tabTopMax - MOVED_PX) removeOverlay() else showOverlay(bounds)

        if ((opening || redirectAt != 0L || openRedirectPending || startCovers.isNotEmpty() || overlay != null) && !pending) {      // come back while a timer runs or a black cover is up (X does not always send an event when the page changes)
            pending = true
            handler.postDelayed(process, RECHECK_MS)
        }
    }

    private fun redirectNow(now: Long) {
        redirectAt = 0L
        holdOffUntil = now + HOLD_OFF_MS
        if (blockFollowing()) tapNotifications() else tapFollowing()      // Following is blocked too: leave the feed for Notifications
        handler.postDelayed(hideStartCover, AFTER_TAP_MS)      // show the screen again once Following is up
    }

    /** Internal view ids near the top of X's tree (the page containers). */
    private fun pageIds(root: AccessibilityNodeInfo): Set<String> {
        val out = HashSet<String>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40) return
            n.viewIdResourceName?.substringAfter(":id/")?.let { out.add(it) }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out
    }

    /**
     * Which tab is the active one? The active tab carries a little dropdown arrow, so its view is wider than its own text.
     * (Comparing whole tab widths no longer works: with list tabs the row scrolls and every tab is as wide as its text.)
     * true = For you, false = Following or one of the lists, null = cannot tell.
     */
    private fun judge(fy: Rect?, fyText: Rect?, fo: Rect?, foText: Rect?): Boolean? {
        if (fy == null || fo == null) { lastJudge = "tabs not found"; return null }
        if (fyText != null && foText != null) {
            val dFy = fy.width() - fyText.width()
            val dFo = fo.width() - foText.width()
            val d = dFy - dFo
            lastJudge = "extra width For you=$dFy Following=$dFo"
            return when {
                d > TAB_WIDTH_MARGIN -> true.also { judgeKind = 1 }
                d < -TAB_WIDTH_MARGIN -> false.also { judgeKind = 2 }
                else -> false      // neither tab carries the arrow: a list tab is the active one
            }
        }
        val d = fy.width() - fo.width()
        lastJudge = "tab widths differ by $d (text not separate)"
        return when {
            d > TAB_WIDTH_MARGIN -> true.also { judgeKind = 1 }
            d < -TAB_WIDTH_MARGIN -> false.also { judgeKind = 2 }
            else -> null
        }
    }

    /** The text of a tab on its own (smaller than the tab view), or null when the tab view is the only node. */
    private fun textBoundsIn(root: AccessibilityNodeInfo, name: String, tab: Rect): Rect? =
        findNodes(root, name, onlyVisible = false)
            .map { n -> Rect().also { n.getBoundsInScreen(it) } }
            .filter { it.centerY() in tab.top..tab.bottom && it.centerX() in tab.left..tab.right }
            .minByOrNull { it.width() * it.height() }
            ?.takeIf { it.width() < tab.width() - 2 }

    /** Black only over the For you tab itself (as wide as the tab), so Following and the list tabs next to it stay usable. */
    private fun fitTabCover(forYou: Rect, following: Rect?) {
        if (startCovers.isEmpty()) return
        val screenW = resources.displayMetrics.widthPixels
        val left = forYou.left.coerceIn(0, screenW)
        val right = (if (following != null && following.left > forYou.left) minOf(forYou.right, following.left) else forYou.right).coerceIn(left, screenW)
        val w = right - left
        if (w < 10) return
        val p = startParams[0]
        if (p.x == left && p.width == w) return
        p.x = left
        p.width = w
        (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(startCovers[0], p)
    }

    /** Scroll the biggest scrollable list on screen one page up; false if it is already at the top (or there is none). */
    private fun scrollToTop(root: AccessibilityNodeInfo): Boolean {
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40) return
            if (n.isScrollable && n.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.id }) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (r.width() * r.height() > bestArea) { bestArea = r.width() * r.height(); best = n }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        val ok = best?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) == true
        log(trace, "Notifications page: scroll up -> $ok")
        return ok
    }

    /** Tap the Notifications icon of the bottom menu. */
    private fun tapNotifications() {
        val root = rootInActiveWindow
        val minTop = resources.displayMetrics.heightPixels * 0.8
        var node: AccessibilityNodeInfo? = null
        if (root != null && root.packageName == X_PACKAGE) {
            node = NOTIFICATIONS.firstNotNullOfOrNull { n ->
                findNodes(root, n, onlyVisible = false).firstOrNull { Rect().also { r -> it.getBoundsInScreen(r) }.top > minTop }
            }
        }
        var target = node
        while (target != null && !target.isClickable) target = target.parent
        if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { lastTap = "Notifications tab: clicked"; return }
        lastTap = "Notifications tab: not found, nothing tapped"
    }

    /** Tap "Following": where X says it is, or (if X cannot be read) where it sits on this phone's screen. */
    private fun tapFollowing() {
        val m = resources.displayMetrics
        var x = m.widthPixels * 0.67f
        var y = m.heightPixels * 0.15f
        val root = rootInActiveWindow
        if (root != null && root.packageName == X_PACKAGE) {
            val row = FOR_YOU.firstNotNullOfOrNull { findTab(root, it) }?.let { n -> Rect().also { n.getBoundsInScreen(it) } }
            val following = row?.let { r -> FOLLOWING.firstNotNullOfOrNull { findFollowingInRow(root, it, r) } }
            if (following != null) {
                val b = Rect().also { following.getBoundsInScreen(it) }
                x = b.exactCenterX()
                y = b.exactCenterY()
            }
        }
        val path = Path().apply { moveTo(x, y) }
        val base = "tap at ${x.toInt()},${y.toInt()}"
        val sent = dispatchGesture(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { lastTap = "$base: done" }
                override fun onCancelled(gestureDescription: GestureDescription?) { lastTap = "$base: cancelled by Android" }
            }, null
        )
        lastTap = "$base: sent=$sent"
    }

    /** Every node whose text or description mentions the tab names, with its details. */
    private fun scanTabs(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val t = node.text?.toString().orEmpty()
            val d = node.contentDescription?.toString().orEmpty()
            val all = "$t $d".lowercase()
            if ("for you" in all || "following" in all) {
                val b = Rect().also { node.getBoundsInScreen(it) }
                sb.append("text='$t' desc='$d' class=${node.className} visible=${node.isVisibleToUser} " +
                    "clickable=${node.isClickable} selected=${node.isSelected} @${b.toShortString()}\n")
            }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        return sb.toString().ifEmpty { "(no node mentions them)\n" }
    }

    /** Text and descriptions of everything X exposes on screen (capped), one per line. */
    private fun dump(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        var count = 0
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || count >= 500) return
            val t = node.text?.toString()
            val d = node.contentDescription?.toString()
            if (!t.isNullOrBlank() || !d.isNullOrBlank()) {
                count++
                val b = Rect().also { node.getBoundsInScreen(it) }
                if (node.isSelected) sb.append("[selected] ")
                if (node.isClickable) sb.append("[clickable] ")
                sb.append(t ?: "").append(" | ").append(d ?: "").append("  @").append(b.toShortString()).append('\n')
            }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        return sb.toString()
    }

    private fun label(node: AccessibilityNodeInfo): String =
        (node.text ?: node.contentDescription)?.toString()?.trim().orEmpty()

    /** All visible nodes whose label starts with [name] (own tree walk: the system's text search missed X's tabs). */
    private fun findNodes(root: AccessibilityNodeInfo, name: String, onlyVisible: Boolean = true): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val l = label(node)
            if ((!onlyVisible || node.isVisibleToUser) && l.startsWith(name, ignoreCase = true) && l.length <= name.length + 40) out.add(node)
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        return out
    }

    private fun area(node: AccessibilityNodeInfo): Int {
        val r = Rect().also { node.getBoundsInScreen(it) }
        return r.width() * r.height()
    }

    /** The tab near the top of the screen; of several matches (the tab view and its text) the biggest one. */
    private fun findTab(root: AccessibilityNodeInfo, name: String): AccessibilityNodeInfo? {
        val maxTop = resources.displayMetrics.heightPixels * 0.3
        return findNodes(root, name, onlyVisible = false)
            .filter { Rect().also { r -> it.getBoundsInScreen(r) }.top < maxTop }
            .maxByOrNull { area(it) }
    }

    /** "Following" also appears elsewhere (profiles, buttons), so only accept the one in the same row, right of "For you". */
    private fun findFollowingInRow(root: AccessibilityNodeInfo, name: String, row: Rect): AccessibilityNodeInfo? =
        findNodes(root, name, onlyVisible = false).filter {
            val b = Rect().also { r -> it.getBoundsInScreen(r) }
            b.centerY() in row.top..row.bottom && b.left >= row.right - 1
        }.maxByOrNull { area(it) }

    private fun isSelected(node: AccessibilityNodeInfo): Boolean =
        node.isSelected || node.parent?.isSelected == true

    private fun showOverlay(bounds: Rect) {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val params = WindowManager.LayoutParams(
            bounds.width(), bounds.height(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bounds.left
            y = bounds.top
        }
        val existing = overlay
        if (existing == null) {
            val v = View(this).apply {
                setBackgroundColor(Color.BLACK)
                setOnTouchListener { _, _ -> true }
            }
            wm.addView(v, params)
            overlay = v
        } else if (bounds != overlayBounds) {
            wm.updateViewLayout(existing, params)
        }
        overlayBounds = Rect(bounds)
    }

    private fun removeOverlay() {
        val v = overlay ?: return
        (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v)
        overlay = null
    }

    companion object {
        @Volatile var instance: ForYouBlockerService? = null
        @Volatile var eventCount = 0
        @Volatile var lastPackage = ""
        @Volatile var lastEventPackage = ""
        @Volatile var lastTap = "-"
        @Volatile var lastReport = ""
        private var lastDumpAt = 0L
        const val PREFS = "prefs"
        const val KEY_BLACK = "black"
        const val KEY_REDIRECT = "redirect"
        const val KEY_BLOCK_ALL = "block_all"
        const val KEY_OPEN_SECONDS = "open_seconds"
        const val KEY_BACK_SECONDS = "back_seconds"
        const val KEY_NOTIF_GO = "notif_go"
        const val KEY_BLOCK_FOLLOWING = "block_following"
        const val KEY_FEEDBACK = "feedback"
        const val FEEDBACK_FILE = "feedback.txt"
        const val FEEDBACK_MAX_BYTES = 300_000L
        @Volatile var lastJudge = "-"
        @Volatile var lastOpen = "-"
        const val DEFAULT_OPEN_SECONDS = 2
        const val DEFAULT_BACK_SECONDS = 1
        private const val DUMP_EVERY_MS = 1500L
        private const val X_PACKAGE = "com.twitter.android"
        // Tab labels in X's interface languages (the service matches by label, so the phone/app language matters)
        private val FOR_YOU = listOf("For you", "Pro vás", "Pre vás", "Für dich", "Dla Ciebie", "Para ti", "Pour vous", "Per te", "Para você", "Voor jou")
        private val FOLLOWING = listOf("Following", "Sledujete", "Sledované", "Folge ich", "Obserwowani", "Siguiendo", "Abonnements", "Seguiti", "Seguindo", "Volgend")
        private const val DEBOUNCE_MS = 80L
        private const val COVER_TOP = 0.115f       // black starts under the profile / X logo row (share of the screen height)
        private const val TAB_ROW_BOTTOM = 0.18f      // the For you / Following row ends here
        private const val LEFT_SHARE = 0.5f           // in that row only the left half is black
        private const val COVER_BOTTOM = 0.88f     // and ends above the bottom menu
        private const val OPEN_GRACE_MS = 250L       // X opening straight on Following: no black screen within this time
        private const val MOVED_PX = 6
        private const val TAB_WIDTH_MARGIN = 15
        private const val COVER_LEASE_MS = 1200L      // the black disappears this long after the last check that wanted it
        private const val HOLD_OFF_MS = 900L
        private const val RECHECK_MS = 250L
        private const val AFTER_TAP_MS = 700L
        private const val SHADE_WINDOW_MS = 4000L         // X opened within this time after the notification shade / a banner changed
        private const val BANNER_WINDOW_MS = 8000L        // ... or this time after X posted a notification
        private const val UNLOCK_QUIET_MS = 3000L         // unlocking the phone shows the system UI too: not a notification
        private const val LOCK_WINDOW_MS = 6000L          // X shown this soon after unlocking, with no other app in between
        private const val NOTIF_WINDOW_MS = 12000L         // opened from a notification: leave X alone this long
        private const val NOTIF_SETTLE_MS = 700L         // the home page must have been showing this long before we go to Notifications
        private const val AFTER_NOTIF_TAP_MS = 3000L
        private const val NOTIF_SCROLL_MAX = 25            // at most this many page-ups to reach the top of Notifications
        private const val NOTIF_SCROLL_GAP_MS = 300L
        private val ADD_TAB = listOf("Add tab", "Přidat kartu", "Pridať kartu", "Registerkarte hinzufügen", "Dodaj kartę", "Añadir pestaña", "Ajouter un onglet", "Aggiungi scheda", "Adicionar guia", "Tabblad toevoegen")
        private val NOTIFICATIONS = listOf("Notifications", "Oznámení", "Upozornenia", "Benachrichtigungen", "Powiadomienia", "Notificaciones", "Notifications", "Notifiche", "Notificações", "Meldingen")
    }
}
