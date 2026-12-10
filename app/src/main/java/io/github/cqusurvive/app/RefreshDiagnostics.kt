package io.github.cqusurvive.app

import android.util.Log

internal inline fun refreshDiagnostic(message: () -> String) {
    if (BuildConfig.DEBUG) Log.d("ReCQU.Refresh", message())
}
