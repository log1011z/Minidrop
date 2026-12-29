package com.minidrop.app.ui

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

/** System file managers use EXTRA_STREAM, ClipData, or (occasionally) data. */
data class SharePayload(val text: String?, val uris: List<Uri>) {
    companion object {
        fun from(intent: Intent): SharePayload {
            if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) {
                return SharePayload(null, emptyList())
            }
            val uris = linkedSetOf<Uri>()
            if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.let { uris.addAll(it) }
            } else {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(uris::add)
            }
            val clip = intent.clipData
            if (clip != null) {
                for (index in 0 until clip.itemCount) clip.getItemAt(index).uri?.let(uris::add)
            }
            if (uris.isEmpty()) intent.data?.let(uris::add)
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
                ?: if (clip != null) {
                    (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).text?.toString() }
                        .joinToString("\n").takeIf { it.isNotBlank() }
                } else null
            // 浏览器有时只将网页地址放在 ClipData 或 data 中。按文字分享，避免当作附件读取。
            val (links, files) = uris.partition {
                it.scheme.equals("https", ignoreCase = true) || it.scheme.equals("http", ignoreCase = true)
            }
            val missing = links.map(Uri::toString).filterNot { text?.contains(it) == true }
            val body = if (missing.isEmpty()) text else (listOfNotNull(text) + missing).joinToString("\n")
            return SharePayload(body, files)
        }
    }
}
