package org.read.mobile

import android.app.Activity
import java.lang.ref.WeakReference

// Activity lifecycle and accessibility-button callbacks both run on the main thread.
internal object ForegroundReaderTask {
    private var top: WeakReference<Activity>? = null

    fun setTop(activity: Activity, isTop: Boolean) {
        if (isTop) top = WeakReference(activity)
        else if (top?.get() === activity) top = null
    }

    fun moveToBack(): Boolean = top?.get()?.moveTaskToBack(true) == true
}
