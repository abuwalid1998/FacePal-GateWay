package example.facepal.sdk.ui

import android.app.Activity
import android.os.Bundle
import example.facepal.sdk.FacePal
import example.facepal.sdk.core.ApprovalStart

/**
 * Opens a payment link (P.3). The link's signature, host and expiry are checked by the approval
 * itself (LinkVerifier) before any payment screen shows; this activity only hands the URL on.
 */
internal class LinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent?.data?.toString()
        if (url != null && url.startsWith("https://") && url.length <= 4096) {
            val handler = FacePal.current.config.onLinkResult
            FacePal.approve(this, ApprovalStart.Link(url)) { handler(it) }
        }
        finish()
    }
}
