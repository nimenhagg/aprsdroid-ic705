package org.aprsdroid.app.service

internal fun promoteToForeground(
    start: (fallback: Boolean) -> Unit,
    onFailure: (fallback: Boolean, error: Exception) -> Unit,
    onStarted: () -> Unit,
): Boolean {
    try {
        start(false)
    } catch (first: Exception) {
        onFailure(false, first)
        try {
            start(true)
        } catch (second: Exception) {
            onFailure(true, second)
            return false
        }
    }
    onStarted()
    return true
}
