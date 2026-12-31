package com.seton.app.capture.assist

import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.view.View
import com.seton.app.capture.media.CorrelatedMediaContext
import com.seton.app.capture.ocr.OcrResult

data class AssistNodeSummary(
    val text: String,
    val selectedSubstring: String?,
)

data class AssistCaptureResult(
    val packageName: String?,
    val activityClass: String?,
    val webUri: String?,
    val isAppProvidedWebUri: Boolean,
    val intentAction: String?,
    val intentData: String?,
    val intentType: String?,
    val structuredData: String?,
    val nodes: List<AssistNodeSummary>,
    val needsScreenshotOcrFallback: Boolean,
    val screenshotOcr: OcrResult? = null,
    val mediaContext: CorrelatedMediaContext? = null,
) {
    val selectedSubstring = nodes.firstNotNullOfOrNull { it.selectedSubstring }
}

object AssistContextExtractor {
    // AssistStructure may fetch windows lazily over Binder. Call on a worker thread.
    fun extract(structure: AssistStructure?, content: AssistContent?): AssistCaptureResult {
        val component = structure?.activityComponent
        val intent = content?.intent
        val nodes = mutableListOf<AssistNodeSummary>()
        val pending = ArrayDeque<AssistStructure.ViewNode>()
        var hasBody = false
        repeat(structure?.windowNodeCount ?: 0) { window ->
            pending.addLast(structure?.getWindowNodeAt(window)?.rootViewNode ?: return@repeat)
            while (pending.isNotEmpty()) {
                val node = pending.removeLast()
                if (node.visibility != View.VISIBLE || node.alpha <= 0f) continue
                for (i in node.childCount - 1 downTo 0) {
                    node.getChildAt(i)?.let(pending::addLast)
                }
                val text = node.text?.toString()?.takeUnless(String::isBlank) ?: continue
                val start = node.textSelectionStart
                val end = node.textSelectionEnd
                val selection = if (start >= 0 && start < end && end <= text.length) {
                    text.substring(start, end)
                } else null
                nodes += AssistNodeSummary(text, selection)
                // Custom readers often expose only short menu labels and a filename.
                // Keep those hints, but request OCR unless we see a selection or prose.
                if (selection != null || looksLikeBody(text)) hasBody = true
            }
        }
        return AssistCaptureResult(
            packageName = component?.packageName,
            activityClass = component?.className,
            webUri = content?.webUri?.toString(),
            isAppProvidedWebUri = content?.isAppProvidedWebUri == true,
            intentAction = intent?.action,
            intentData = intent?.dataString,
            intentType = intent?.type,
            structuredData = content?.structuredData,
            nodes = nodes,
            needsScreenshotOcrFallback = !hasBody,
        )
    }

    private fun looksLikeBody(text: String): Boolean {
        val line = text.trim()
        if (line.endsWith(".pdf", ignoreCase = true)) return false
        return '\n' in line || line.length >= 80 || line.count { it.isWhitespace() } >= 5
    }
}
