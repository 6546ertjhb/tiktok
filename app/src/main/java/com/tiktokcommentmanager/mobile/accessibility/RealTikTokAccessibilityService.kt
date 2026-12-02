package com.tiktokcommentmanager.mobile.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.tiktokcommentmanager.mobile.data.CommentItem
import com.tiktokcommentmanager.mobile.data.VisitDatabaseHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.random.Random

class RealTikTokAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var runJob: Job? = null
    private var timerJob: Job? = null

    @Volatile
    private var stopRequested = false

    private lateinit var db: VisitDatabaseHelper

    private data class TikTokWindowSlot(
        val slotIndex: Int, // 1 = Top/Single, 2 = Bottom/Clone
        val windowId: Int,
        val label: String,
        val bounds: Rect,
        val root: AccessibilityNodeInfo,
    )

    private data class CommentCandidate(
        val key: String,
        val displayLabel: String,
        val commentText: String,
        val tapX: Float,
        val tapY: Float,
        val altTapX: Float?,
        val altTapY: Float?,
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        db = VisitDatabaseHelper.getInstance(applicationContext)
        RealTikTokEngine.serviceInstance = this
        RealTikTokEngine.updateStatus("Helper Ready — Single or Dual Split Screen")
        RealTikTokEngine.emitLog("SUCCESS", "[TikTok App] Accessibility Helper connected (Dual Split-Screen supported).")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Active coordination runs inside coroutine loop
    }

    override fun onInterrupt() {
        stopAllWork()
    }

    override fun onDestroy() {
        stopAllWork()
        if (RealTikTokEngine.serviceInstance === this) {
            RealTikTokEngine.serviceInstance = null
        }
        RealTikTokEngine.notifyStateChanged()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Scans visible comments across Single OR Dual Split-Screen TikTok windows
     * into SQLite, then scrolls each scanned sheet back toward the top.
     */
    fun startScanAllComments() {
        if (RealTikTokEngine.isRunning) return
        if (!::db.isInitialized) db = VisitDatabaseHelper.getInstance(applicationContext)

        stopRequested = false
        RealTikTokEngine.activeMode = RealTikTokEngine.Mode.SCANNING_COMMENTS
        RealTikTokEngine.scannedCommentsCount = 0
        RealTikTokEngine.updateStatus("Loading comments...")
        RealTikTokEngine.emitLog("INFO", "[Scan] Reading open TikTok comment sheets...")

        runJob = scope.launch {
            val sessionSeen = mutableSetOf<String>()
            val stallMap = mutableMapOf<Int, Int>()
            val scrollMap = mutableMapOf<Int, Int>()
            val doneSlots = mutableSetOf<Int>()
            var slotCursor = 0

            try {
                while (!stopRequested) {
                    val slots = findVisibleTikTokWindows()
                    RealTikTokEngine.visibleWindowCount = slots.size
                    if (slots.isEmpty()) {
                        RealTikTokEngine.updateStatus("Open TikTok (or Dual Split Screen)...")
                        delay(1000)
                        continue
                    }

                    val pendingSlots = slots.filter { !doneSlots.contains(it.slotIndex) }
                    if (pendingSlots.isEmpty()) {
                        RealTikTokEngine.emitLog("SUCCESS", "[Scan] Finished loading ${sessionSeen.size} comments.")
                        break
                    }

                    val slot = pendingSlots[slotCursor % pendingSlots.size]
                    slotCursor++

                    if (!isCommentsSheetVisible(slot.root, slot.bounds)) {
                        if (tryOpenCommentsButton(slot.root, slot.bounds)) {
                            RealTikTokEngine.updateStatus("[${slot.label}] Opening comments...")
                            delay(1250)
                            continue
                        }
                        val nextStall = (stallMap[slot.slotIndex] ?: 0) + 1
                        stallMap[slot.slotIndex] = nextStall
                        RealTikTokEngine.updateStatus("[${slot.label}] Open video Comments...")
                        if (nextStall >= 8) doneSlots.add(slot.slotIndex)
                        delay(850)
                        continue
                    }

                    val found = extractVisibleCommentCandidates(
                        root = slot.root,
                        windowBounds = slot.bounds,
                        visitedKeys = emptySet(),
                        seenSession = sessionSeen,
                    )
                    if (found.isNotEmpty()) {
                        val videoTag = "tiktok_real_app_slot_${slot.slotIndex}"
                        val items = found.map { c ->
                            sessionSeen.add(c.key)
                            CommentItem(
                                commentUid = VisitDatabaseHelper.buildCommentUid(
                                    videoTag,
                                    c.displayLabel,
                                    c.commentText,
                                ),
                                videoUrl = videoTag,
                                username = c.displayLabel,
                                commentText = c.commentText,
                                likesCount = 0,
                            )
                        }
                        db.upsertComments(videoTag, items)
                        RealTikTokEngine.scannedCommentsCount = sessionSeen.size
                        stallMap[slot.slotIndex] = 0
                        RealTikTokEngine.updateStatus("[${slot.label}] Loaded ${sessionSeen.size} comments")
                        RealTikTokEngine.emitLog("INFO", "[${slot.label}] Loaded ${sessionSeen.size} (+${items.size}).")
                    } else {
                        stallMap[slot.slotIndex] = (stallMap[slot.slotIndex] ?: 0) + 1
                    }

                    val totalScrolls = scrollMap[slot.slotIndex] ?: 0
                    if ((stallMap[slot.slotIndex] ?: 0) >= 8 || totalScrolls >= 300) {
                        doneSlots.add(slot.slotIndex)
                        continue
                    }

                    val listBounds = findCommentsListBounds(slot.root, slot.bounds)
                    if (listBounds != null) {
                        performSwipe(
                            startX = listBounds.centerX().toFloat(),
                            startY = listBounds.top + listBounds.height() * 0.80f,
                            endX = listBounds.centerX().toFloat(),
                            endY = listBounds.top + listBounds.height() * 0.22f,
                            durationMs = 340L,
                        )
                        scrollMap[slot.slotIndex] = totalScrolls + 1
                    }
                    delay(if (slots.size >= 2) 550L else 850L)
                }

                // Scroll each scanned window back toward top comments
                if (!stopRequested) {
                    val finalSlots = findVisibleTikTokWindows()
                    for (slot in finalSlots) {
                        val scrolled = scrollMap[slot.slotIndex] ?: 0
                        if (scrolled <= 0) continue
                        val backPulls = (scrolled / 2).coerceIn(2, 10)
                        val listBounds = findCommentsListBounds(slot.root, slot.bounds) ?: continue
                        RealTikTokEngine.updateStatus("[${slot.label}] Returning to top...")
                        repeat(backPulls) {
                            if (stopRequested) return@repeat
                            performSwipe(
                                startX = listBounds.centerX().toFloat(),
                                startY = listBounds.top + listBounds.height() * 0.25f,
                                endX = listBounds.centerX().toFloat(),
                                endY = listBounds.top + listBounds.height() * 0.85f,
                                durationMs = 240L,
                            )
                            delay(240L)
                        }
                    }
                }
            } finally {
                RealTikTokEngine.activeMode = RealTikTokEngine.Mode.IDLE
                RealTikTokEngine.updateStatus(
                    if (stopRequested) "Load stopped (${RealTikTokEngine.scannedCommentsCount})"
                    else "Loaded ${RealTikTokEngine.scannedCommentsCount} comments — Tap Start!"
                )
            }
        }
    }

    /**
     * Supports both Single Full-Screen TikTok AND Dual Split-Screen (Top Real + Bottom Clone).
     * Alternates visits across visible TikTok windows using a shared visited_profiles DB and
     * closed-loop schedule pacing so total targetVisits finishes inside durationMinutes.
     */
    fun startAutoVisit(targetVisits: Int, durationMinutes: Double) {
        if (RealTikTokEngine.isRunning) return
        if (!::db.isInitialized) db = VisitDatabaseHelper.getInstance(applicationContext)

        stopRequested = false
        RealTikTokEngine.activeMode = RealTikTokEngine.Mode.AUTO_VISITING
        RealTikTokEngine.sessionVisitedCount = 0
        RealTikTokEngine.topVisitsCount = 0
        RealTikTokEngine.bottomVisitsCount = 0

        val startMs = System.currentTimeMillis()
        val totalBudgetMs = (durationMinutes.coerceIn(1.0, 1440.0) * 60_000.0).toLong()
        val deadlineMs = startMs + totalBudgetMs

        RealTikTokEngine.elapsedMs = 0L
        RealTikTokEngine.remainingMs = totalBudgetMs
        val initialWindows = findVisibleTikTokWindows()
        RealTikTokEngine.visibleWindowCount = initialWindows.size

        val startModeTag = if (initialWindows.size >= 2) "Dual (Top + Clone)" else "Real TikTok"
        RealTikTokEngine.updateStatus("$startModeTag: $targetVisits in ${durationMinutes.toInt()}m...")
        RealTikTokEngine.emitLog(
            "INFO",
            "[$startModeTag] Started: $targetVisits unique visits scheduled in ${durationMinutes.toInt()} min."
        )

        timerJob = scope.launch {
            while (RealTikTokEngine.activeMode == RealTikTokEngine.Mode.AUTO_VISITING && !stopRequested) {
                val now = System.currentTimeMillis()
                RealTikTokEngine.elapsedMs = (now - startMs).coerceAtLeast(0L)
                RealTikTokEngine.remainingMs = (deadlineMs - now).coerceAtLeast(0L)
                RealTikTokEngine.notifyStateChanged()
                if (now >= deadlineMs || RealTikTokEngine.sessionVisitedCount >= targetVisits) {
                    stopRequested = true
                    break
                }
                delay(1000L)
            }
        }

        runJob = scope.launch {
            val visitedKeys = db.getAllVisitedUsernames()
            val seenSessionSignatures = mutableSetOf<String>()
            val emptyScrollsMap = mutableMapOf<Int, Int>()
            val exhaustedSlots = mutableSetOf<Int>()
            var slotCursor = 0
            var visitsSinceBreak = 0
            var nextBreakAt = Random.nextInt(10, 16)
            var lastDiagLogMs = 0L

            try {
                while (!stopRequested &&
                    System.currentTimeMillis() < deadlineMs &&
                    RealTikTokEngine.sessionVisitedCount < targetVisits
                ) {
                    val slots = findVisibleTikTokWindows()
                    RealTikTokEngine.visibleWindowCount = slots.size
                    if (slots.isEmpty()) {
                        RealTikTokEngine.updateStatus("Open Real or Dual TikTok comments...")
                        val now = System.currentTimeMillis()
                        if (now - lastDiagLogMs > 5000L) {
                            lastDiagLogMs = now
                            RealTikTokEngine.emitLog("INFO", "[TikTok App] Waiting for TikTok window on screen...")
                        }
                        delay(900)
                        continue
                    }

                    val activeSlots = slots.filter { !exhaustedSlots.contains(it.slotIndex) }
                    if (activeSlots.isEmpty()) {
                        RealTikTokEngine.updateStatus("End of comments — open next video...")
                        val now = System.currentTimeMillis()
                        if (now - lastDiagLogMs > 6000L) {
                            lastDiagLogMs = now
                            RealTikTokEngine.emitLog("INFO", "[TikTok App] End of comments — swipe to next video & open comments to continue.")
                        }
                        exhaustedSlots.clear()
                        emptyScrollsMap.clear()
                        delay(2500L)
                        continue
                    }

                    val slot = activeSlots[slotCursor % activeSlots.size]
                    slotCursor++

                    if (!isCommentsSheetVisible(slot.root, slot.bounds)) {
                        if (looksLikeProfilePage(slot.root)) {
                            RealTikTokEngine.updateStatus("[${slot.label}] Returning to comments...")
                            ensureReturnedToComments(slot)
                            delay(420)
                            continue
                        }
                        if (tryOpenCommentsButton(slot.root, slot.bounds)) {
                            RealTikTokEngine.updateStatus("[${slot.label}] Opening comments...")
                            delay(1250)
                            continue
                        }
                        RealTikTokEngine.updateStatus("[${slot.label}] Open video Comments...")
                        val now = System.currentTimeMillis()
                        if (now - lastDiagLogMs > 5000L) {
                            lastDiagLogMs = now
                            RealTikTokEngine.emitLog("INFO", "[${slot.label}] Open comments sheet on a TikTok video.")
                        }
                        delay(850)
                        continue
                    }

                    val candidates = extractVisibleCommentCandidates(
                        root = slot.root,
                        windowBounds = slot.bounds,
                        visitedKeys = visitedKeys,
                        seenSession = seenSessionSignatures,
                    )
                    if (candidates.isEmpty()) {
                        val listBounds = findCommentsListBounds(slot.root, slot.bounds)
                        if (listBounds != null) {
                            RealTikTokEngine.updateStatus("[${slot.label}] Scrolling comments...")
                            performSwipe(
                                startX = listBounds.centerX().toFloat(),
                                startY = listBounds.top + listBounds.height() * 0.78f,
                                endX = listBounds.centerX().toFloat(),
                                endY = listBounds.top + listBounds.height() * 0.24f,
                                durationMs = 360L,
                            )
                            val emp = (emptyScrollsMap[slot.slotIndex] ?: 0) + 1
                            emptyScrollsMap[slot.slotIndex] = emp
                            if (emp == 3 || emp == 10) {
                                RealTikTokEngine.emitLog("INFO", "[${slot.label}] Scrolling for unvisited commenters...")
                            }
                            if (emp >= 20) {
                                exhaustedSlots.add(slot.slotIndex)
                                RealTikTokEngine.emitLog("WARNING", "[${slot.label}] End of comments reached.")
                            }
                            delay(if (activeSlots.size >= 2) 520L else Random.nextLong(750L, 1150L))
                        } else {
                            val now = System.currentTimeMillis()
                            if (now - lastDiagLogMs > 5000L) {
                                lastDiagLogMs = now
                                RealTikTokEngine.emitLog("WARNING", "[${slot.label}] Comments list not detected yet — scroll comments once manually.")
                            }
                            emptyScrollsMap[slot.slotIndex] = (emptyScrollsMap[slot.slotIndex] ?: 0) + 1
                            delay(700)
                        }
                        continue
                    }

                    emptyScrollsMap[slot.slotIndex] = 0
                    val candidate = candidates.first()

                    val cycleStartMs = System.currentTimeMillis()
                    val remainingBudgetMs = (deadlineMs - cycleStartMs).coerceAtLeast(1000L)
                    val remainingTarget = (targetVisits - RealTikTokEngine.sessionVisitedCount).coerceAtLeast(1)
                    val idealCycleMs = (remainingBudgetMs.toDouble() / remainingTarget.toDouble()).toLong()

                    seenSessionSignatures.add(candidate.key)
                    if (visitedKeys.contains(candidate.key)) continue

                    RealTikTokEngine.updateStatus("[${slot.label}] Opening ${candidate.displayLabel}...")
                    performTap(candidate.tapX, candidate.tapY)

                    var profileSlot = waitForProfilePage(slot, timeoutMs = 4500L)
                    if (profileSlot == null && !stopRequested && candidate.altTapX != null && candidate.altTapY != null) {
                        ensureReturnedToComments(slot)
                        delay(280)
                        if (!stopRequested) {
                            performTap(candidate.altTapX, candidate.altTapY)
                            profileSlot = waitForProfilePage(slot, timeoutMs = 3600L)
                        }
                    }
                    if (stopRequested) break

                    if (profileSlot == null) {
                        RealTikTokEngine.emitLog("INFO", "[${slot.label}] Skipped ${candidate.displayLabel} (profile did not open).")
                        ensureReturnedToComments(slot)
                        delay(380)
                        continue
                    }

                    val realHandle = extractHandleFromProfile(profileSlot.root)
                    val finalKey = if (!realHandle.isNullOrBlank()) {
                        VisitDatabaseHelper.normalizeUsername(realHandle)
                    } else {
                        candidate.key
                    }

                    if (visitedKeys.contains(finalKey)) {
                        RealTikTokEngine.updateStatus("[${slot.label}] Skipped @$finalKey (visited)")
                        ensureReturnedToComments(profileSlot)
                        delay(340)
                        continue
                    }

                    visitedKeys.add(candidate.key)
                    visitedKeys.add(finalKey)
                    val videoTag = "tiktok_real_app_slot_${slot.slotIndex}"
                    db.upsertComments(
                        videoTag,
                        listOf(
                            CommentItem(
                                commentUid = VisitDatabaseHelper.buildCommentUid(
                                    videoTag,
                                    realHandle ?: candidate.displayLabel,
                                    candidate.commentText,
                                ),
                                videoUrl = videoTag,
                                username = realHandle ?: candidate.displayLabel,
                                commentText = candidate.commentText,
                                likesCount = 0,
                            )
                        ),
                    )
                    db.markProfileVisited(finalKey, videoTag, slot.slotIndex)
                    if (candidate.key != finalKey) {
                        db.markProfileVisited(candidate.key, videoTag, slot.slotIndex)
                    }

                    RealTikTokEngine.sessionVisitedCount++
                    if (slot.slotIndex == 1) {
                        RealTikTokEngine.topVisitsCount++
                    } else {
                        RealTikTokEngine.bottomVisitsCount++
                    }

                    val doneCount = RealTikTokEngine.sessionVisitedCount
                    val label = if (!realHandle.isNullOrBlank()) "@$realHandle" else candidate.displayLabel
                    RealTikTokEngine.updateStatus("[${slot.label}] $label ($doneCount/$targetVisits)")
                    RealTikTokEngine.emitLog("SUCCESS", "[${slot.label}] Visited $label ($doneCount / $targetVisits)")

                    // Adapt dwell dynamically so tight and relaxed Minute budgets both finish on time
                    val preSwipeDwell = when {
                        idealCycleMs < 3800L -> Random.nextLong(350L, 550L)
                        idealCycleMs < 6000L -> Random.nextLong(650L, 950L)
                        idealCycleMs < 9000L -> Random.nextLong(1000L, 1450L)
                        else -> Random.nextLong(1450L, 2100L)
                    }
                    delay(preSwipeDwell)

                    if (!stopRequested) {
                        performSwipe(
                            startX = profileSlot.bounds.left + profileSlot.bounds.width() * Random.nextDouble(0.4, 0.6).toFloat(),
                            startY = profileSlot.bounds.top + profileSlot.bounds.height() * 0.72f,
                            endX = profileSlot.bounds.left + profileSlot.bounds.width() * Random.nextDouble(0.4, 0.6).toFloat(),
                            endY = profileSlot.bounds.top + profileSlot.bounds.height() * 0.40f,
                            durationMs = 280L,
                        )
                    }

                    val postSwipeDwell = when {
                        idealCycleMs < 3800L -> Random.nextLong(350L, 550L)
                        idealCycleMs < 6000L -> Random.nextLong(650L, 950L)
                        idealCycleMs < 9000L -> Random.nextLong(1000L, 1450L)
                        else -> Random.nextLong(1600L, 2700L)
                    }
                    delay(postSwipeDwell)

                    RealTikTokEngine.updateStatus("[${slot.label}] Returning to comments...")
                    ensureReturnedToComments(profileSlot)
                    visitsSinceBreak++

                    val spentMs = System.currentTimeMillis() - cycleStartMs
                    val minGap = if (idealCycleMs < 4000L) 120L else 300L
                    val rawGapMs = (idealCycleMs - spentMs).coerceAtLeast(minGap)
                    val maxAllowedMs = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
                    val pacedWaitMs = (rawGapMs * Random.nextDouble(0.90, 1.10)).toLong()
                        .coerceAtMost(maxAllowedMs)

                    if (visitsSinceBreak >= nextBreakAt && idealCycleMs >= 9500L && !stopRequested) {
                        val breakMs = minOf(maxOf(pacedWaitMs, 7_500L), maxAllowedMs)
                        visitsSinceBreak = 0
                        nextBreakAt = Random.nextInt(10, 16)
                        RealTikTokEngine.updateStatus("Rest break (${breakMs / 1000}s)...")
                        delay(breakMs)
                    } else if (pacedWaitMs > 0L && !stopRequested) {
                        if (pacedWaitMs > 2200L) {
                            RealTikTokEngine.updateStatus("Next in ${pacedWaitMs / 1000}s ($doneCount/$targetVisits)")
                        }
                        delay(pacedWaitMs)
                    }
                }
            } finally {
                timerJob?.cancel()
                timerJob = null
                RealTikTokEngine.activeMode = RealTikTokEngine.Mode.IDLE
                val doneReason = when {
                    RealTikTokEngine.sessionVisitedCount >= targetVisits ->
                        "Completed $targetVisits / $targetVisits!"
                    System.currentTimeMillis() >= deadlineMs ->
                        "Time finished (${RealTikTokEngine.sessionVisitedCount}/$targetVisits)"
                    stopRequested ->
                        "Stopped (${RealTikTokEngine.sessionVisitedCount}/$targetVisits)"
                    else ->
                        "Finished (${RealTikTokEngine.sessionVisitedCount} visited)"
                }
                RealTikTokEngine.updateStatus(doneReason)
                RealTikTokEngine.emitLog("INFO", "[TikTok App] $doneReason")
            }
        }
    }

    fun stopAllWork() {
        stopRequested = true
        timerJob?.cancel()
        timerJob = null
        runJob?.cancel()
        runJob = null
        RealTikTokEngine.activeMode = RealTikTokEngine.Mode.IDLE
        RealTikTokEngine.notifyStateChanged()
    }

    /**
     * Collects all currently visible TikTok windows on screen (1 in Full Screen, or 2 in Dual Split Screen).
     * Ordered Top-to-Bottom / Left-to-Right: slot 1 = Top (Real), slot 2 = Bottom (Clone).
     */
    private fun findVisibleTikTokWindows(): List<TikTokWindowSlot> {
        val rawMatches = mutableListOf<Triple<Int, Rect, AccessibilityNodeInfo>>()
        val winList = try {
            windows
        } catch (_: Exception) {
            null
        }

        if (!winList.isNullOrEmpty()) {
            for (win in winList) {
                if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = win.root ?: continue
                val rect = Rect()
                win.getBoundsInScreen(rect)
                if (rect.height() < 160 || rect.width() < 160) continue
                if (isTikTokWindow(root, rect)) {
                    rawMatches.add(Triple(win.id, rect, root))
                }
            }
        }

        if (rawMatches.isEmpty()) {
            val activeRoot = rootInActiveWindow
            if (activeRoot != null) {
                val rect = Rect()
                activeRoot.getBoundsInScreen(rect)
                if (rect.width() <= 0 || rect.height() <= 0) {
                    val dm = resources.displayMetrics
                    rect.set(0, 0, dm.widthPixels, dm.heightPixels)
                }
                if (isTikTokWindow(activeRoot, rect)) {
                    rawMatches.add(Triple(activeRoot.windowId, rect, activeRoot))
                }
            }
        }

        val sorted = rawMatches
            .distinctBy { "${it.first}:${it.second.top}:${it.second.left}" }
            .sortedWith(compareBy<Triple<Int, Rect, AccessibilityNodeInfo>> { it.second.top }.thenBy { it.second.left })
            .take(2)

        return sorted.mapIndexed { idx, (winId, rect, root) ->
            val label = when {
                sorted.size >= 2 && idx == 0 -> "Top"
                sorted.size >= 2 && idx == 1 -> "Clone"
                else -> "TikTok"
            }
            TikTokWindowSlot(
                slotIndex = idx + 1,
                windowId = winId,
                label = label,
                bounds = rect,
                root = root,
            )
        }
    }

    private fun refreshSlotWindow(slot: TikTokWindowSlot): TikTokWindowSlot? {
        val slots = findVisibleTikTokWindows()
        return slots.firstOrNull { it.windowId == slot.windowId }
            ?: slots.firstOrNull { it.slotIndex == slot.slotIndex }
    }

    private fun isTikTokWindow(root: AccessibilityNodeInfo, bounds: Rect? = null): Boolean {
        val pkg = root.packageName?.toString()?.lowercase().orEmpty()
        if (pkg.isBlank() || pkg == packageName.lowercase() || pkg == "com.android.systemui") {
            return false
        }
        if (pkg.contains("musically") || pkg.contains("trill") || pkg.contains("tiktok")) {
            return true
        }
        val b = bounds ?: Rect().also { root.getBoundsInScreen(it) }
        return isCommentsSheetVisible(root, b) || looksLikeProfilePage(root) || hasCommentButton(root)
    }

    private fun nodeHintLower(node: AccessibilityNodeInfo): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString()?.trim()?.lowercase().orEmpty()
        } else {
            ""
        }
    }

    private fun isCommentsSheetVisible(root: AccessibilityNodeInfo, windowBounds: Rect? = null): Boolean {
        val nodes = collectAllNodes(root)
        var hasAddComment = false
        var hasCommentsHeader = false
        for (n in nodes) {
            val t = n.text?.toString()?.trim()?.lowercase().orEmpty()
            val d = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val h = nodeHintLower(n)
            if (t.contains("add comment") || d.contains("add comment") || h.contains("add comment") ||
                t.contains("write a comment") || h.contains("write a comment")
            ) {
                hasAddComment = true
                break
            }
            if (Regex("^\\d[\\d,.kmb]*\\s+comments?$").matches(t) ||
                t == "comments" ||
                t == "no comments yet" ||
                Regex("^\\d[\\d,.kmb]*\\s+comments?$").matches(d)
            ) {
                hasCommentsHeader = true
            }
        }
        if (hasAddComment || hasCommentsHeader) return true

        val b = windowBounds ?: Rect().also { root.getBoundsInScreen(it) }
        return findCommentsRecyclerNode(root, b) != null
    }

    private fun hasCommentButton(root: AccessibilityNodeInfo): Boolean {
        for (n in collectAllNodes(root)) {
            val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            if (desc.contains("comment") && !desc.contains("add comment")) {
                return true
            }
        }
        return false
    }

    private fun tryOpenCommentsButton(root: AccessibilityNodeInfo, windowBounds: Rect): Boolean {
        val nodes = collectAllNodes(root)
        val rightThreshold = windowBounds.left + windowBounds.width() * 0.65f
        for (n in nodes) {
            val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            if (desc.contains("comment") && !desc.contains("add comment")) {
                val rect = Rect()
                n.getBoundsInScreen(rect)
                if (rect.width() > 10 &&
                    rect.height() > 10 &&
                    rect.centerX() > rightThreshold &&
                    windowBounds.contains(rect.centerX(), rect.centerY())
                ) {
                    scope.launch { performTap(rect.centerX().toFloat(), rect.centerY().toFloat()) }
                    return true
                }
            }
        }
        return false
    }

    private fun findCommentsRecyclerNode(
        root: AccessibilityNodeInfo,
        windowBounds: Rect,
    ): AccessibilityNodeInfo? {
        val nodes = collectAllNodes(root)
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE

        for ((index, n) in nodes.withIndex()) {
            val cls = n.className?.toString().orEmpty()
            if (cls.contains("ViewPager", ignoreCase = true) ||
                cls.contains("HorizontalScrollView", ignoreCase = true)
            ) {
                continue
            }
            if (!n.isScrollable && !cls.contains("RecyclerView", ignoreCase = true)) continue

            val r = Rect()
            n.getBoundsInScreen(r)
            if (r.width() < windowBounds.width() * 0.50f || r.height() < windowBounds.height() * 0.18f) {
                continue
            }
            if (r.bottom < windowBounds.top + windowBounds.height() * 0.35f) continue

            var compactRowsWithText = 0
            var fullPageChildren = 0
            val maxChecks = minOf(n.childCount, 12)
            for (i in 0 until maxChecks) {
                val child = n.getChild(i) ?: continue
                val cr = Rect()
                child.getBoundsInScreen(cr)
                if (cr.height() >= windowBounds.height() * 0.72f && r.top <= windowBounds.top + 40) {
                    fullPageChildren++
                } else if (cr.height() in 32..(windowBounds.height() * 0.55f).toInt()) {
                    val rowHasText = collectAllNodes(child, maxNodes = 40).any {
                        !it.text.isNullOrBlank()
                    }
                    if (rowHasText) compactRowsWithText++
                }
            }

            if (fullPageChildren > 0 && compactRowsWithText == 0) continue

            var score = compactRowsWithText * 25
            if (cls.contains("RecyclerView", ignoreCase = true)) score += 15
            if (r.top > windowBounds.top + (windowBounds.height() * 0.08f).toInt()) score += 20
            if (r.height() < windowBounds.height() * 0.88f) score += 12
            score += (index / 25)

            if (score > bestScore && (compactRowsWithText > 0 || r.height() < windowBounds.height() * 0.85f)) {
                bestScore = score
                bestNode = n
            }
        }
        return bestNode
    }

    private fun findCommentsListBounds(root: AccessibilityNodeInfo, windowBounds: Rect): Rect? {
        val list = findCommentsRecyclerNode(root, windowBounds) ?: return null
        return Rect().apply { list.getBoundsInScreen(this) }
    }

    private fun extractVisibleCommentCandidates(
        root: AccessibilityNodeInfo,
        windowBounds: Rect,
        visitedKeys: Set<String>,
        seenSession: Set<String>,
    ): List<CommentCandidate> {
        val dm = resources.displayMetrics
        val list = findCommentsRecyclerNode(root, windowBounds) ?: return emptyList()
        val listRect = Rect()
        list.getBoundsInScreen(listRect)

        val out = mutableListOf<CommentCandidate>()
        for (i in 0 until list.childCount) {
            val row = list.getChild(i) ?: continue
            val rowRect = Rect()
            row.getBoundsInScreen(rowRect)
            if (rowRect.height() < 32 || rowRect.height() > windowBounds.height() * 0.68f) continue

            val rowTexts = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
            var bestAvatarRect: Rect? = null
            var bestAvatarArea = 0
            val minAvatarPx = (dm.density * 24).toInt().coerceAtLeast(24)

            for (child in collectAllNodes(row, maxNodes = 80)) {
                val r = Rect()
                child.getBoundsInScreen(r)
                val txt = child.text?.toString()?.trim().orEmpty()
                if (txt.isNotBlank()) {
                    rowTexts.add(child to r)
                } else {
                    val cls = child.className?.toString().orEmpty()
                    val isImgOrAvatar = cls.contains("Image", ignoreCase = true) ||
                        cls.contains("Avatar", ignoreCase = true) ||
                        cls.contains("Drawee", ignoreCase = true) ||
                        child.isClickable
                    val area = r.width() * r.height()
                    if (isImgOrAvatar &&
                        r.left < rowRect.left + (dm.density * 44).toInt() &&
                        r.top < rowRect.top + (dm.density * 68).toInt() &&
                        r.width() in minAvatarPx..260 &&
                        r.height() in minAvatarPx..260 &&
                        area > bestAvatarArea
                    ) {
                        bestAvatarArea = area
                        bestAvatarRect = r
                    }
                }
            }

            val cleanedTexts = rowTexts
                .sortedBy { it.second.top }
                .filter { (node, rect) ->
                    val t = node.text?.toString()?.trim().orEmpty()
                    !isNoiseText(t) && rect.left < rowRect.right - (dm.density * 48).toInt()
                }

            val authorPair = cleanedTexts.firstOrNull() ?: continue
            val authorName = authorPair.first.text?.toString()?.trim().orEmpty()
            val commentSnippet = cleanedTexts.drop(1).firstOrNull()?.first?.text?.toString()?.trim().orEmpty()
                .ifBlank { "(comment)" }
            if (authorName.length < 2) continue

            val key = "app_${VisitDatabaseHelper.normalizeUsername("${authorName}_${commentSnippet.take(18)}")}"
            if (key.length <= 4 || visitedKeys.contains(key) || seenSession.contains(key)) continue

            // Tap directly on author's text near its left start, not empty right padding
            val authorNameTapX = (authorPair.second.left + (dm.density * 22).toInt())
                .coerceAtMost(authorPair.second.centerX())
                .toFloat()
            val authorNameTapY = authorPair.second.centerY().toFloat()

            val primaryRect = bestAvatarRect ?: authorPair.second
            if (primaryRect.top < listRect.top + 4 || primaryRect.bottom > listRect.bottom - 4) continue
            if (!windowBounds.contains(primaryRect.centerX(), primaryRect.centerY())) continue

            val primaryTapX = if (bestAvatarRect != null) bestAvatarRect.centerX().toFloat() else authorNameTapX
            val primaryTapY = primaryRect.centerY().toFloat()

            val altValid = bestAvatarRect != null &&
                authorPair.second.top >= listRect.top + 4 &&
                authorPair.second.bottom <= listRect.bottom - 4 &&
                windowBounds.contains(authorNameTapX.toInt(), authorNameTapY.toInt())

            out.add(
                CommentCandidate(
                    key = key,
                    displayLabel = authorName,
                    commentText = commentSnippet,
                    tapX = primaryTapX,
                    tapY = primaryTapY,
                    altTapX = if (altValid) authorNameTapX else null,
                    altTapY = if (altValid) authorNameTapY else null,
                )
            )
        }
        return out
    }

    private fun isNoiseText(raw: String): Boolean {
        val t = raw.trim().lowercase()
        if (t.isBlank()) return true
        if (t in setOf(
                "reply", "hide", "like", "liked", "pinned", "pinned comment", "author",
                "creator", "follow", "following", "add comment...", "see translation",
                "translate", "just now", "yesterday", "today", "show more", "load more",
                "tap to retry", "no comments yet", "comments", "view more replies",
                "view replies", "top comment", "· creator", "· author"
            )
        ) {
            return true
        }
        if (t.startsWith("view ") && t.contains("repl")) return true
        if (t.startsWith("liked by ")) return true
        if (t.startsWith("replying to ")) return true
        if (Regex("^\\d+[smhdw](\\s*ago)?$").matches(t)) return true
        if (Regex("^\\d{1,2}-\\d{1,2}$").matches(t)) return true
        if (Regex("^\\d+(?:\\.\\d+)?[kmb]?$").matches(t)) return true
        if (Regex("^\\d[\\d,.kmb]*\\s+comments?$").matches(t)) return true
        return false
    }

    private suspend fun waitForProfilePage(targetSlot: TikTokWindowSlot, timeoutMs: Long): TikTokWindowSlot? {
        val start = System.currentTimeMillis()
        val deadline = start + timeoutMs
        while (System.currentTimeMillis() < deadline && !stopRequested) {
            delay(320)
            val fresh = refreshSlotWindow(targetSlot) ?: continue
            val hits = countProfileSignals(fresh.root)
            val inComments = isCommentsSheetVisible(fresh.root, fresh.bounds)
            if (!inComments && (hits >= 2 || (hits >= 1 && System.currentTimeMillis() - start > 1800L))) {
                return fresh
            }
        }
        return null
    }

    private fun looksLikeProfilePage(root: AccessibilityNodeInfo): Boolean {
        return countProfileSignals(root) >= 2
    }

    private fun countProfileSignals(root: AccessibilityNodeInfo): Int {
        var hits = 0
        for (n in collectAllNodes(root, maxNodes = 800)) {
            val t = n.text?.toString()?.trim()?.lowercase().orEmpty()
            val d = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            if (t == "following" || t == "followers" || t == "likes" || t == "follow" ||
                t == "message" || t == "follow back" || t == "edit profile" || t == "share profile" ||
                d.contains("followers") || d.contains("following") || d == "follow"
            ) {
                hits++
            } else if (t.startsWith("@") && t.length > 2 && !t.contains(" ")) {
                hits++
            }
            if (hits >= 3) break
        }
        return hits
    }

    private fun extractHandleFromProfile(root: AccessibilityNodeInfo): String? {
        for (n in collectAllNodes(root, maxNodes = 600)) {
            val t = n.text?.toString()?.trim().orEmpty()
            val m = Regex("^@([A-Za-z0-9_.]{2,32})$").find(t)
            if (m != null) return m.groupValues[1]
        }
        return null
    }

    private suspend fun ensureReturnedToComments(targetSlot: TikTokWindowSlot) {
        val fresh0 = refreshSlotWindow(targetSlot) ?: return
        if (isCommentsSheetVisible(fresh0.root, fresh0.bounds)) return

        if (!tryTapWindowBackButton(fresh0.root, fresh0.bounds)) {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }

        val deadline = System.currentTimeMillis() + 3400L
        var retriedBack = false
        while (System.currentTimeMillis() < deadline && !stopRequested) {
            delay(380)
            val fresh = refreshSlotWindow(targetSlot) ?: return
            if (isCommentsSheetVisible(fresh.root, fresh.bounds)) return
            if (!retriedBack && System.currentTimeMillis() > deadline - 1600L && looksLikeProfilePage(fresh.root)) {
                retriedBack = true
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
        }
    }

    private suspend fun tryTapWindowBackButton(root: AccessibilityNodeInfo, bounds: Rect): Boolean {
        val dm = resources.displayMetrics
        val maxLeft = bounds.left + (dm.density * 72).toInt()
        val maxTop = bounds.top + (dm.density * 110).toInt()
        for (n in collectAllNodes(root, maxNodes = 400)) {
            val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            if (desc.contains("back") || desc.contains("navigate up") || desc.contains("return")) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.width() in 16..180 && r.height() in 16..180 && r.left < maxLeft && r.top < maxTop) {
                    performTap(r.centerX().toFloat(), r.centerY().toFloat())
                    return true
                }
            }
        }
        return false
    }

    private fun collectAllNodes(
        root: AccessibilityNodeInfo,
        maxNodes: Int = 1400,
    ): List<AccessibilityNodeInfo> {
        val list = ArrayList<AccessibilityNodeInfo>(minOf(maxNodes, 128))
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        while (queue.isNotEmpty() && list.size < maxNodes) {
            val node = queue.removeFirst()
            list.add(node)
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return list
    }

    private suspend fun performTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 55L)
        dispatchGestureAwait(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun performSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
    ) {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        dispatchGestureAwait(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription): Boolean =
        suspendCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        cont.resume(false)
                    }
                },
                null,
            )
            if (!dispatched) cont.resume(false)
        }
}
