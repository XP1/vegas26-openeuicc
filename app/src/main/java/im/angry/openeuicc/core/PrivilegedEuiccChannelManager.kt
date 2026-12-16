package im.angry.openeuicc.core

import android.content.Context
import im.angry.openeuicc.di.AppContainer
import im.angry.openeuicc.util.*

class PrivilegedEuiccChannelManager(appContainer: AppContainer, context: Context) :
    DefaultEuiccChannelManager(appContainer, context) {
    override val uiccCards: Collection<UiccCardInfoCompat>
        get() = tm.uiccCardsInfoCompat

    // Clean up channels left open in TelephonyManager
    // due to a (potentially) forced restart
    // This should be called every time the application is restarted
    fun closeAllStaleChannels() {
        val isMtkUiccClf = runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java, String::class.java)
                .invoke(null, "ro.vendor.mtk_uicc_clf", "") == "1"
        }.getOrDefault(false)
        val useEcm = isMtkUiccClf && EuiccCardManagerLpa.isAvailable(context)

        for (card in tm.uiccCardsInfoCompat) {
            // Skip internal eUICCs managed by EuiccCardController (isEs10=true) on MediaTek MIPC
            if (useEcm && card.isEuicc && !card.isRemovable) {
                continue
            }
            // Start at logical channel 1; channel 0 is the basic channel and cannot be closed.
            var consecutiveFailures = 0
            for (channel in 1 until 20) {
                try {
                    tm.iccCloseLogicalChannelBySlot(card.physicalSlotIndex, channel)
                    consecutiveFailures = 0
                } catch (_: Exception) {
                    consecutiveFailures++
                    if (consecutiveFailures >= 4) {
                        break
                    }
                }
            }
        }
    }

    override suspend fun notifyEuiccProfilesChanged(logicalSlotId: Int) {
        val channel = findEuiccChannelByLogicalSlot(logicalSlotId, EuiccChannel.SecureElementId.DEFAULT) ?: return
        appContainer.subscriptionManager.tryRefreshCachedEuiccInfo(channel.cardId)
    }
}
