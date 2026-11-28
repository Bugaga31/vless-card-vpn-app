package com.vlesscardvpn.core

/** 1.2.197: a change of the Android validation signal on the selected network is a hint to the watchdog,
 *  never proof that the VPN route works: rising (the network recovered, retry) and falling (the network
 *  just degraded, re-probe now instead of waiting out the watchdog period) edges both wake it. */
class NetworkValidationWake {
    private var handle: String? = null
    private var validated: Boolean? = null

    @Synchronized fun observe(observed: String, selected: String?, nowValidated: Boolean): Boolean {
        if (observed.isBlank() || observed != selected) return false
        if (handle != observed) {
            handle = observed
            validated = nowValidated
            return false
        }
        val changed = validated != null && validated != nowValidated
        validated = nowValidated
        return changed
    }

    @Synchronized fun reset() { handle = null; validated = null }
}
