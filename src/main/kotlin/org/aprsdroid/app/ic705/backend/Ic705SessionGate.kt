// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.backend

/** Serializes fixed-port sessions across APRS service and backend replacements. */
class Ic705SessionGate {
    private var owner: Lease? = null
    private var unavailable = false

    internal enum class Status { AVAILABLE, BUSY, UNAVAILABLE }

    @Synchronized
    internal fun acquire(): Pair<Status, Lease?> {
        if (unavailable) return Status.UNAVAILABLE to null
        if (owner != null) return Status.BUSY to null
        return Status.AVAILABLE to Lease().also { owner = it }
    }

    internal inner class Lease {
        fun markUnavailable() = synchronized(this@Ic705SessionGate) {
            if (owner === this) unavailable = true
        }

        fun release() = synchronized(this@Ic705SessionGate) {
            if (owner === this) {
                owner = null
                unavailable = false
            }
        }
    }
}
