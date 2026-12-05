// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import org.aprsdroid.app.ic705.protocol.Ic705ConnectionInfoAnnouncement

/** Authentication fields and the latest announcement used to encode CONTROL requests. */
internal class Ic705ControlWireState(private val profile: Ic705RxWireProfile) {
    var tokenRequest: Int = 0
        private set
    var radioToken: Int = 0
        private set
    var connectionAnnouncement: Ic705ConnectionInfoAnnouncement? = null
        private set
    private var authInnerSequence = profile.initialAuthInnerSequence

    fun reset(initialTokenRequest: Int = 0) {
        connectionAnnouncement = null
        tokenRequest = initialTokenRequest
        radioToken = 0
        authInnerSequence = profile.initialAuthInnerSequence
    }

    fun updateRadioToken(token: Int) {
        radioToken = token
    }

    fun updateTokens(tokenRequest: Int, radioToken: Int) {
        this.tokenRequest = tokenRequest
        this.radioToken = radioToken
    }

    fun acceptAnnouncement(announcement: Ic705ConnectionInfoAnnouncement) {
        connectionAnnouncement = announcement
        updateTokens(announcement.header.tokenRequest, announcement.header.token)
    }

    fun loginInnerSequence(): Int =
        if (profile.loginAdvancesAuthSequence) nextInnerSequence() else authInnerSequence

    fun nextInnerSequence(): Int {
        val current = authInnerSequence
        authInnerSequence = (current + 1) and 0xffff
        return current
    }
}
