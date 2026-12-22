// src/main/java/com/superclipboard/service/PasteAccessibilityService.kt
package com.superclipboard.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import com.superclipboard.R
import com.superclipboard.SuperClipboardApp
import com.superclipboard.data.local.AppDatabase
import com.superclipboard.ui.MainActivity
import com.superclipboard.util.Constants
import kotlinx.coroutines.*

/**
 * Accessibility Service that handles the core text injection logic.
 */
class PasteAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "PasteAccessibility"

        @Volatile
        var instance: PasteAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val dao by lazy { AppDatabase.getInstance(applicationContext).massiveTextDao() }
    private var lastFocusedEditableNode: AccessibilityNodeInfo? = null
    private var injectionJob: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        serviceInfo = serviceInfo?.apply {
            eventTypes = AccessibilityEvent.TYPE_VIEW_FOCUSED or
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.DEFAULT
            notificationTimeout = 100
        }

        Log.i(TAG, "Accessibility Service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val source = event?.source ?: return

        if (source.isEditable && source.isFocused) {
            updateLastFocusedEditableNode(source)
            return
        }

        val focused = source.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            updateLastFocusedEditableNode(focused)
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "Accessibility Service interrupted")
        cancelInjection()
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        serviceScope.cancel()
        @Suppress("DEPRECATION")
        lastFocusedEditableNode?.recycle()
        lastFocusedEditableNode = null
        Log.i(TAG, "Accessibility Service destroyed")
    }

    private fun updateLastFocusedEditableNode(node: AccessibilityNodeInfo) {
        try {
            @Suppress("DEPRECATION")
            lastFocusedEditableNode?.recycle()
            @Suppress("DEPRECATION")
            lastFocusedEditableNode = AccessibilityNodeInfo.obtain(node)
        } catch (_: Exception) { }
    }

    /**
     * Find the currently focused editable node in the active window.
     */
    fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val focusedNode = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focusedNode != null && focusedNode.isEditable) {
            updateLastFocusedEditableNode(focusedNode)
            return focusedNode
        }

        val root = rootInActiveWindow ?: return null
        val fromTree = findEditableNode(root)
        if (fromTree != null) {
            updateLastFocusedEditableNode(fromTree)
            return fromTree
        }

        val cached = lastFocusedEditableNode ?: return null
        return try {
            if (cached.refresh() && cached.isEditable) cached else null
        } catch (_: Exception) {
            null
        }
    }

    private fun findEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isFocused) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditableNode(child)
            if (found != null) return found
        }

        if (node.isEditable && node.isVisibleToUser) {
            return node
        }

        return null
    }

    /**
     * Injects massive text from Room DB into the focused EditText in chunks.
     */
    fun injectText(
        textId: Long,
        onProgress: (Float, String) -> Unit,
        onComplete: () -> Unit,
        onError: (String) -> Unit
    ) {
        cancelInjection()

        injectionJob = serviceScope.launch {
            try {
                val totalLength = withContext(Dispatchers.IO) {
                    dao.getContentLength(textId)
                } ?: run {
                    onError("Text not found in database")
                    return@launch
                }

                if (totalLength <= 0) {
                    onError("Text is empty")
                    return@launch
                }

                val targetNode = findFocusedEditableNode()
                if (targetNode == null) {
                    onError("No editable text field found. Tap a text field in the target app first.")
                    return@launch
                }

                val chunkSize = Constants.INJECTION_CHUNK_SIZE
                val totalChunks = (totalLength + chunkSize - 1) / chunkSize

                val sampleContent = withContext(Dispatchers.IO) {
                    dao.getContentChunk(textId, 0, minOf(totalLength, 2000))
                } ?: ""

                val isFormatted = sampleContent.contains("\n") ||
                        sampleContent.contains("\r") ||
                        sampleContent.contains("\t") ||
                        sampleContent.contains("  ")

                Log.i(TAG, "Starting injection: $totalLength chars. Strategy: ${if (isFormatted) "Clipboard (Robust Formatting)" else "SetText (Fast)"}")

                showInjectionNotification("Starting injection...", 0)

                var offset = 0
                var chunkIndex = 0

                while (offset < totalLength && isActive) {
                    val currentChunkSize = minOf(chunkSize, totalLength - offset)
                    val chunk = withContext(Dispatchers.IO) {
                        dao.getContentChunk(textId, offset, currentChunkSize)
                    } ?: break

                    chunkIndex++
                    val progress = offset.toFloat() / totalLength
                    val statusMsg = "Injecting chunk $chunkIndex/$totalChunks (${(progress * 100).toInt()}%)"

                    val currentNode = findFocusedEditableNode() ?: targetNode

                    val success = if (isFormatted) {
                        injectViaClipboard(currentNode, chunk, clearFirst = (offset == 0), expectedOffset = offset)
                    } else {
                        injectViaSetText(currentNode, chunk) ||
                                injectViaClipboard(currentNode, chunk, clearFirst = (offset == 0), expectedOffset = offset)
                    }

                    if (!success) {
                        Log.e(TAG, "Injection failed at chunk $chunkIndex")
                        onError("Target app rejected the injection. Make sure the text field is still focused.")
                        cancelInjectionNotification()
                        return@launch
                    }

                    onProgress(progress, statusMsg)
                    showInjectionNotification(statusMsg, (progress * 100).toInt())

                    offset += chunk.length

                    delay(if (isFormatted) 200 else Constants.INJECTION_CHUNK_DELAY_MS)
                }

                cancelInjectionNotification()
                onProgress(1f, "Injection Complete")
                onComplete()

                Log.i(TAG, "Injection complete: $totalLength chars in $chunkIndex chunks")

            } catch (e: CancellationException) {
                Log.i(TAG, "Injection cancelled")
                cancelInjectionNotification()
                onError("Injection cancelled")
            } catch (e: OutOfMemoryError) {
                Log.e(TAG, "OOM during injection", e)
                cancelInjectionNotification()
                onError("Out of memory. The text is too large for the target app to handle.")
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected error during injection", e)
                cancelInjectionNotification()
                onError("Error: ${e.message}")
            }
        }
    }

    private fun injectViaSetText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /**
     * Injects text via system ClipboardManager + ACTION_PASTE.
     * Uses expectedOffset as fallback when node.text is truncated by Binder limits.
     */
    private suspend fun injectViaClipboard(
        node: AccessibilityNodeInfo,
        text: String,
        clearFirst: Boolean,
        expectedOffset: Int
    ): Boolean {
        return try {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clip = android.content.ClipData.newPlainText("chunk", text)
            clipboard.setPrimaryClip(clip)

            delay(100)
            node.refresh()

            if (clearFirst) {
                val selectArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, Int.MAX_VALUE)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectArgs)
            } else {
                val reportedLength = if (node.isShowingHintText) 0 else (node.text?.length ?: 0)
                val endCursor = maxOf(reportedLength, expectedOffset)
                val selectArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, endCursor)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, endCursor)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectArgs)
            }

            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (e: Exception) {
            Log.e(TAG, "Clipboard paste failed", e)
            false
        }
    }

    fun cancelInjection() {
        injectionJob?.cancel()
        injectionJob = null
        cancelInjectionNotification()
    }

    private fun showInjectionNotification(status: String, progress: Int) {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, SuperClipboardApp.NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_clipboard)
            .setContentTitle("SuperClipboard - Injecting Text")
            .setContentText(status)
            .setProgress(100, progress, false)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .build()

        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(SuperClipboardApp.NOTIFICATION_ID, notification)
    }

    private fun cancelInjectionNotification() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(SuperClipboardApp.NOTIFICATION_ID)
    }
}
