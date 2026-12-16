package im.angry.openeuicc.core

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.flow.Flow
import net.typeblog.lpac_jni.EuiccInfo2
import net.typeblog.lpac_jni.HttpInterface
import net.typeblog.lpac_jni.LocalProfileAssistant
import net.typeblog.lpac_jni.LocalProfileInfo
import net.typeblog.lpac_jni.LocalProfileNotification
import net.typeblog.lpac_jni.ProfileClass
import net.typeblog.lpac_jni.ProfileDownloadCallback
import net.typeblog.lpac_jni.ProfileDownloadInput
import net.typeblog.lpac_jni.ProfileDownloadState
import net.typeblog.lpac_jni.impl.HttpInterfaceImpl
import org.json.JSONObject
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * LocalProfileAssistant backed by AOSP's EuiccCardManager (EuiccCardController),
 * which sends ES10x APDUs and channel close commands with isEs10=true.
 */
class EuiccCardManagerLpa(
    private val context: Context,
    private val eidValue: String,
    private val portIndex: Int,
    verboseLoggingFlow: Flow<Boolean>,
    ignoreTLSCertificateFlow: Flow<Boolean>,
    httpProxyFlow: Flow<String>,
) : LocalProfileAssistant {
    companion object {
        private const val TAG = "EuiccCardManagerLpa"
        private const val RESULT_OK = 0
        private const val TIMEOUT_SEC = 30L
        private const val ALL_NOTIFICATIONS = 0x0F

        fun isAvailable(context: Context): Boolean =
            runCatching { context.getSystemService("euicc_card") != null }.getOrDefault(false)
    }

    private val ecm: Any = requireNotNull(context.getSystemService("euicc_card")) {
        "euicc_card system service unavailable"
    }
    private val ecmClass: Class<*> = ecm.javaClass
    private val callbackClass: Class<*> =
        Class.forName("android.telephony.euicc.EuiccCardManager\$ResultCallback")
    private val executor: Executor = Executors.newSingleThreadExecutor()
    private val http: HttpInterface =
        HttpInterfaceImpl(verboseLoggingFlow, ignoreTLSCertificateFlow, httpProxyFlow)

    private fun <T> invokeEcm(methodName: String, vararg args: Any?): T {
        val future = CompletableFuture<Pair<Int, Any?>>()
        val cb = Proxy.newProxyInstance(
            callbackClass.classLoader,
            arrayOf(callbackClass),
        ) { _, method, cbArgs ->
            if (method.name == "onComplete" && cbArgs != null && cbArgs.size >= 2) {
                future.complete((cbArgs[0] as Int) to cbArgs[1])
            }
            null
        }
        val m = ecmClass.methods.firstOrNull { method ->
            method.name == methodName && method.parameterCount == args.size + 2
        } ?: throw NoSuchMethodException("EuiccCardManager.$methodName(${args.size + 2} params)")

        m.invoke(ecm, *args, executor, cb)
        val (code, res) = future.get(TIMEOUT_SEC, TimeUnit.SECONDS)
        if (code != RESULT_OK) {
            throw IllegalStateException("EuiccCardManager.$methodName failed with resultCode=$code")
        }
        @Suppress("UNCHECKED_CAST")
        return res as T
    }

    override val valid: Boolean
        get() = eidValue.isNotBlank() && runCatching {
            invokeEcm<Array<*>?>("requestAllProfiles", eidValue)
            true
        }.getOrElse { e ->
            Log.w(TAG, "EuiccCardManager validation failed for EID=$eidValue", e)
            false
        }

    override val eID: String
        get() = eidValue

    override val euiccInfo2: EuiccInfo2?
        get() = null

    override val profiles: List<LocalProfileInfo>
        get() {
            val raw = invokeEcm<Array<*>?>("requestAllProfiles", eidValue) ?: return emptyList()
            return raw.filterNotNull().map { p ->
                val cls = p.javaClass
                val iccid = cls.getMethod("getIccid").invoke(p) as String
                val stateInt = cls.getMethod("getState").invoke(p) as Int
                val name = (cls.getMethod("getProfileName").invoke(p) as? String).orEmpty()
                val nickname = (cls.getMethod("getNickname").invoke(p) as? String).orEmpty()
                val spn = (cls.getMethod("getServiceProviderName").invoke(p) as? String).orEmpty()
                val pClassInt = cls.getMethod("getProfileClass").invoke(p) as Int
                LocalProfileInfo(
                    iccid = iccid,
                    state = if (stateInt == 1) LocalProfileInfo.State.Enabled else LocalProfileInfo.State.Disabled,
                    name = name,
                    nickName = nickname,
                    providerName = spn,
                    isdpAID = "",
                    profileClass = when (pClassInt) {
                        0 -> ProfileClass.Testing
                        1 -> ProfileClass.Provisioning
                        else -> ProfileClass.Operational
                    },
                )
            }
        }

    override val notifications: List<LocalProfileNotification>
        get() {
            val raw = invokeEcm<Array<*>?>("retrieveNotificationList", eidValue, ALL_NOTIFICATIONS)
                ?: return emptyList()
            return raw.filterNotNull().map { n ->
                val cls = n.javaClass
                val seq = (cls.getMethod("getSeq").invoke(n) as Int).toLong()
                val event = cls.getMethod("getEvent").invoke(n) as Int
                val addr = (cls.getMethod("getTargetAddr").invoke(n) as? String).orEmpty()
                val op = when (event) {
                    1 -> LocalProfileNotification.Operation.Install
                    2 -> LocalProfileNotification.Operation.Enable
                    4 -> LocalProfileNotification.Operation.Disable
                    8 -> LocalProfileNotification.Operation.Delete
                    else -> LocalProfileNotification.Operation.Install
                }
                LocalProfileNotification(seq, op, addr, "")
            }
        }

    override fun setEs10xMss(mss: Byte) {
        // Managed by framework EuiccCardController
    }

    override fun enableProfile(iccid: String, refresh: Boolean): Boolean = runCatching {
        val m = ecmClass.getMethod(
            "switchToProfile",
            String::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Executor::class.java,
            callbackClass,
        )
        val future = CompletableFuture<Int>()
        val cb = Proxy.newProxyInstance(callbackClass.classLoader, arrayOf(callbackClass)) { _, method, cbArgs ->
            if (method.name == "onComplete" && cbArgs != null && cbArgs.isNotEmpty()) {
                future.complete(cbArgs[0] as Int)
            }
            null
        }
        m.invoke(ecm, eidValue, iccid, portIndex, refresh, executor, cb)
        future.get(TIMEOUT_SEC, TimeUnit.SECONDS) == RESULT_OK
    }.getOrDefault(false)

    override fun disableProfile(iccid: String, refresh: Boolean): Boolean = runCatching {
        invokeEcm<Any?>("disableProfile", eidValue, iccid, refresh)
        true
    }.getOrDefault(false)

    override fun deleteProfile(iccid: String): Boolean = runCatching {
        invokeEcm<Any?>("deleteProfile", eidValue, iccid)
        true
    }.getOrDefault(false)

    override fun setNickname(iccid: String, nickname: String) {
        runCatching {
            invokeEcm<Any?>("setNickname", eidValue, iccid, nickname)
        }.onFailure {
            throw LocalProfileAssistant.ProfileRenameException()
        }
    }

    override fun euiccMemoryReset() {
        invokeEcm<Any?>("resetMemory", eidValue, 0x07)
    }

    override fun deleteNotification(seqNumber: Long): Boolean = runCatching {
        invokeEcm<Any?>("removeNotificationFromList", eidValue, seqNumber.toInt())
        true
    }.getOrDefault(false)

    override fun handleNotification(seqNumber: Long): Boolean = runCatching {
        val n = invokeEcm<Any?>("retrieveNotification", eidValue, seqNumber.toInt()) ?: return false
        val addr = (n.javaClass.getMethod("getTargetAddr").invoke(n) as? String).orEmpty()
        val data = n.javaClass.getMethod("getData").invoke(n) as? ByteArray ?: return false
        if (addr.isBlank()) return false
        val body = JSONObject().put("pendingNotification", Base64.encodeToString(data, Base64.NO_WRAP)).toString()
        val resp = http.transmit(
            "https://$addr/gsma/rsp2/es9plus/handleNotification",
            body.toByteArray(),
            arrayOf("Content-Type: application/json"),
        )
        resp.rcode in 200..299
    }.getOrDefault(false)

    override fun downloadProfile(input: ProfileDownloadInput, callback: ProfileDownloadCallback) {
        callback.onStatusUpdate(ProfileDownloadState.Preparing())
        val challenge = invokeEcm<ByteArray>("requestEuiccChallenge", eidValue)
        val info1 = invokeEcm<ByteArray>("requestEuiccInfo1", eidValue)

        callback.onStatusUpdate(ProfileDownloadState.Connecting())
        val initReq = JSONObject()
            .put("smdpAddress", input.address)
            .put("euiccChallenge", Base64.encodeToString(challenge, Base64.NO_WRAP))
            .put("euiccInfo1", Base64.encodeToString(info1, Base64.NO_WRAP))
            .toString()
        val initRespRaw = http.transmit(
            "https://${input.address}/gsma/rsp2/es9plus/initiateAuthentication",
            initReq.toByteArray(),
            arrayOf("Content-Type: application/json"),
        )
        if (initRespRaw.rcode !in 200..299) {
            throw LocalProfileAssistant.ProfileDownloadException("initiateAuthentication HTTP ${initRespRaw.rcode}", initRespRaw, null, null, null)
        }
        val initJson = JSONObject(String(initRespRaw.data))
        val txId = initJson.getString("transactionId")
        val serverSigned1 = Base64.decode(initJson.getString("serverSigned1"), Base64.DEFAULT)
        val serverSig1 = Base64.decode(initJson.getString("serverSignature1"), Base64.DEFAULT)
        val ciPkId = Base64.decode(initJson.getString("euiccCiPKIdToBeUsed"), Base64.DEFAULT)
        val serverCert = Base64.decode(initJson.getString("serverCertificate"), Base64.DEFAULT)

        callback.onStatusUpdate(ProfileDownloadState.Authenticating())
        val authResp = invokeEcm<ByteArray>(
            "authenticateServer",
            eidValue,
            input.matchingId.orEmpty(),
            serverSigned1,
            serverSig1,
            ciPkId,
            serverCert,
        )
        val authReq = JSONObject()
            .put("transactionId", txId)
            .put("authenticateServerResponse", Base64.encodeToString(authResp, Base64.NO_WRAP))
            .toString()
        val authHttp = http.transmit(
            "https://${input.address}/gsma/rsp2/es9plus/authenticateClient",
            authReq.toByteArray(),
            arrayOf("Content-Type: application/json"),
        )
        if (authHttp.rcode !in 200..299) {
            throw LocalProfileAssistant.ProfileDownloadException("authenticateClient HTTP ${authHttp.rcode}", authHttp, null, null, null)
        }
        val authJson = JSONObject(String(authHttp.data))
        val confirmState = ProfileDownloadState.ConfirmingDownload(null)
        if (!callback.onStatusUpdate(confirmState)) {
            runCatching { invokeEcm<ByteArray>("cancelSession", eidValue, txId.toByteArray(), 0) }
            return
        }
        val cc = confirmState.confirmationCode ?: input.confirmationCode
        val hashCc = cc?.let {
            MessageDigest.getInstance("SHA-256").digest((it + txId).toByteArray())
        }
        val smdpSigned2 = Base64.decode(authJson.getString("smdpSigned2"), Base64.DEFAULT)
        val smdpSig2 = Base64.decode(authJson.getString("smdpSignature2"), Base64.DEFAULT)
        val smdpCert = Base64.decode(authJson.getString("smdpCertificate"), Base64.DEFAULT)

        callback.onStatusUpdate(ProfileDownloadState.Downloading())
        val prepResp = invokeEcm<ByteArray>("prepareDownload", eidValue, hashCc, smdpSigned2, smdpSig2, smdpCert)
        val bppReq = JSONObject()
            .put("transactionId", txId)
            .put("prepareDownloadResponse", Base64.encodeToString(prepResp, Base64.NO_WRAP))
            .toString()
        val bppHttp = http.transmit(
            "https://${input.address}/gsma/rsp2/es9plus/getBoundProfilePackage",
            bppReq.toByteArray(),
            arrayOf("Content-Type: application/json"),
        )
        if (bppHttp.rcode !in 200..299) {
            throw LocalProfileAssistant.ProfileDownloadException("getBoundProfilePackage HTTP ${bppHttp.rcode}", bppHttp, null, null, null)
        }
        val bppJson = JSONObject(String(bppHttp.data))
        val bpp = Base64.decode(bppJson.getString("boundProfilePackage"), Base64.DEFAULT)

        callback.onStatusUpdate(ProfileDownloadState.Finalizing())
        invokeEcm<ByteArray>("loadBoundProfilePackage", eidValue, bpp)
    }

    override fun close() {
        // Managed by framework EuiccCardController
    }
}
