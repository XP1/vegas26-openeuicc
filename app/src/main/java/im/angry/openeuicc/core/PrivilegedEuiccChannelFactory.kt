package im.angry.openeuicc.core

import android.content.Context
import android.util.Log
import im.angry.openeuicc.R
import im.angry.openeuicc.util.*
import kotlinx.coroutines.flow.first

class PrivilegedEuiccChannelFactory(context: Context) : DefaultEuiccChannelFactory(context),
    PrivilegedEuiccContextMarker {
    override val openEuiccMarkerContext: Context
        get() = context

    @Suppress("NAME_SHADOWING")
    override suspend fun tryOpenEuiccChannel(
        port: UiccPortInfoCompat,
        isdrAid: ByteArray,
        seId: EuiccChannel.SecureElementId,
    ): EuiccChannel? {
        val port = port as RealUiccPortInfoCompat
        if (port.card.isRemovable) {
            // Attempt unprivileged (OMAPI) before TelephonyManager
            // but still try TelephonyManager in case OMAPI is broken
            super.tryOpenEuiccChannel(port, isdrAid, seId)?.let { return it }
        }

        if (port.card.isEuicc || preferenceRepository.removableTelephonyManagerFlow.first()) {
            val cardEid = port.card.eid?.takeIf { it.isNotBlank() }
            val isMtkUiccClf = runCatching {
                Class.forName("android.os.SystemProperties")
                    .getMethod("get", String::class.java, String::class.java)
                    .invoke(null, "ro.vendor.mtk_uicc_clf", "") == "1"
            }.getOrDefault(false)

            if (port.card.isEuicc && !port.card.isRemovable && isMtkUiccClf &&
                cardEid != null && EuiccCardManagerLpa.isAvailable(context)
            ) {
                Log.i(
                    DefaultEuiccChannelManager.TAG,
                    "Using EuiccCardManager (isEs10=true) for slot ${port.card.physicalSlotIndex} port ${port.portIndex}"
                )
                return EuiccCardManagerChannel(
                    context,
                    port,
                    cardEid,
                    isdrAid,
                    seId,
                    context.preferenceRepository.verboseLoggingFlow,
                    context.preferenceRepository.ignoreTLSCertificateFlow,
                    context.preferenceRepository.httpProxyFlow,
                )
            }

            Log.i(
                DefaultEuiccChannelManager.TAG,
                "Trying TelephonyManager for slot ${port.card.physicalSlotIndex} port ${port.portIndex}"
            )
            try {
                val tmChannel = EuiccChannelImpl(
                    context.getString(R.string.channel_type_telephony_manager),
                    port,
                    TelephonyManagerApduInterface(
                        port,
                        telephonyManager,
                        context.preferenceRepository.verboseLoggingFlow
                    ),
                    isdrAid,
                    seId,
                    context.preferenceRepository.verboseLoggingFlow,
                    context.preferenceRepository.ignoreTLSCertificateFlow,
                    context.preferenceRepository.httpProxyFlow,
                    context.preferenceRepository.es10xMssFlow,
                )
                if (tmChannel.valid) {
                    return tmChannel
                }
                tmChannel.close()
                if (port.card.isEuicc && cardEid != null && EuiccCardManagerLpa.isAvailable(context)) {
                    Log.i(
                        DefaultEuiccChannelManager.TAG,
                        "TelephonyManager channel invalid; falling back to EuiccCardManager for slot ${port.card.physicalSlotIndex} port ${port.portIndex}"
                    )
                    return EuiccCardManagerChannel(
                        context,
                        port,
                        cardEid,
                        isdrAid,
                        seId,
                        context.preferenceRepository.verboseLoggingFlow,
                        context.preferenceRepository.ignoreTLSCertificateFlow,
                        context.preferenceRepository.httpProxyFlow,
                    )
                }
            } catch (_: IllegalArgumentException) {
                // Failed
                Log.w(
                    DefaultEuiccChannelManager.TAG,
                    "TelephonyManager APDU interface unavailable for slot ${port.card.physicalSlotIndex} port ${port.portIndex} with ISD-R AID: ${isdrAid.encodeHex()}."
                )
            }
        }

        return super.tryOpenEuiccChannel(port, isdrAid, seId)
    }
}
