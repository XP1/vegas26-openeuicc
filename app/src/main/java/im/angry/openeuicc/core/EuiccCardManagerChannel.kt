package im.angry.openeuicc.core

import android.content.Context
import im.angry.openeuicc.util.*
import kotlinx.coroutines.flow.Flow
import net.typeblog.lpac_jni.ApduInterface
import net.typeblog.lpac_jni.LocalProfileAssistant

class EuiccCardManagerChannel(
    context: Context,
    override val port: RealUiccPortInfoCompat,
    eid: String,
    override val isdrAid: ByteArray,
    override val seId: EuiccChannel.SecureElementId,
    verboseLoggingFlow: Flow<Boolean>,
    ignoreTLSCertificateFlow: Flow<Boolean>,
    httpProxyFlow: Flow<String>,
) : EuiccChannel {
    override val type: String = "EuiccCardManager"
    override val slotId: Int = port.card.physicalSlotIndex
    override val logicalSlotId: Int = port.logicalSlotIndex
    override val portId: Int = port.portIndex

    override val apduInterface: ApduInterface = object : ApduInterface {
        override val valid: Boolean get() = lpa.valid
        override fun connect() {}
        override fun disconnect() {}
        override fun logicalChannelOpen(aid: ByteArray): Int = 1
        override fun logicalChannelClose(handle: Int) {}
        override fun transmit(handle: Int, tx: ByteArray): ByteArray = byteArrayOf()
    }

    override val lpa: LocalProfileAssistant = EuiccCardManagerLpa(
        context = context,
        eidValue = eid,
        portIndex = port.portIndex,
        verboseLoggingFlow = verboseLoggingFlow,
        ignoreTLSCertificateFlow = ignoreTLSCertificateFlow,
        httpProxyFlow = httpProxyFlow,
    )

    override val atr: ByteArray? = null

    override val valid: Boolean
        get() = lpa.valid

    override var hasMultipleSE: Boolean = false

    override fun close() = lpa.close()
}
