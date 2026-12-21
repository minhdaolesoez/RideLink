package com.ridelink.intercom.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * NSD/mDNS advertiser + browser for `_ridelink._udp.` on the local subnet.
 *
 * Resolution is serialized through a channel because Android's NsdManager
 * drops or throttles concurrent resolveService() calls. UDP beacons remain
 * the primary discovery path on hotspots where mDNS is unreliable; NSD is an
 * additional rendezvous for router LANs.
 */
class NsdDiscovery(
    context: Context,
    private val nodeId: String,
    displayName: String,
    private val controlPort: Int,
    private val isRelay: Boolean,
    private val onPeerResolved: (NsdPeer) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    data class NsdPeer(
        val peerId: String,
        val name: String,
        val host: String,
        val controlPort: Int,
        val isRelay: Boolean,
    )

    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val displayName = displayName
    private val resolveQueue = Channel<NsdServiceInfo>(Channel.UNLIMITED)
    private val resolvingNames = ConcurrentHashMap.newKeySet<String>()

    private var registeredName: String? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var resolveJob: Job? = null

    fun start(scope: CoroutineScope) {
        val manager = nsdManager
        if (manager == null) {
            onStatus("NSD is not available on this device; using UDP beacons only")
            return
        }
        register(manager, scope)
        startDiscovery(manager, scope)
        resolveJob = scope.launch(Dispatchers.IO) {
            for (service in resolveQueue) {
                try {
                    resolveOne(manager, service)
                } finally {
                    resolvingNames.remove(service.serviceName)
                }
            }
        }
    }

    fun stop() {
        val manager = nsdManager ?: return
        resolveQueue.close()
        resolveJob?.cancel()
        resolveJob = null
        discoveryListener?.let { listener -> runCatching { manager.stopServiceDiscovery(listener) } }
        discoveryListener = null
        registrationListener?.let { listener -> runCatching { manager.unregisterService(listener) } }
        registrationListener = null
        resolvingNames.clear()
    }

    private fun register(manager: NsdManager, scope: CoroutineScope) {
        val safeName = displayName.ifBlank { "Rider" }.take(20)
        val serviceName = "RideLink-${safeName}-${nodeId.take(4)}"
        val info = NsdServiceInfo().apply {
            this.serviceName = serviceName
            this.serviceType = Wire.NSD_SERVICE_TYPE
            port = controlPort
            setAttribute("id", nodeId)
            setAttribute("name", displayName.ifBlank { "Rider" }.take(Wire.MAX_NAME_BYTES))
            setAttribute("relay", if (isRelay) "1" else "0")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(registered: NsdServiceInfo) {
                registeredName = registered.serviceName
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                onStatus("NSD advertise failed ($errorCode); UDP beacons still active")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = listener
        try {
            @Suppress("DEPRECATION")
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (t: Throwable) {
            onStatus("NSD advertise error: ${t.message ?: "unknown"}")
        }
    }

    private fun startDiscovery(manager: NsdManager, scope: CoroutineScope) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!isRideLinkServiceType(service.serviceType)) return
                if (service.serviceName == registeredName) return
                if (resolvingNames.add(service.serviceName)) {
                    resolveQueue.trySend(service)
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                resolvingNames.remove(service.serviceName)
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                onStatus("NSD discovery failed to start ($errorCode); UDP beacons still active")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = listener
        try {
            @Suppress("DEPRECATION")
            manager.discoverServices(Wire.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (t: Throwable) {
            onStatus("NSD discovery error: ${t.message ?: "unknown"}")
        }
    }

    private fun isRideLinkServiceType(type: String?): Boolean =
        type?.trimEnd('.')?.equals(Wire.NSD_SERVICE_TYPE.trimEnd('.'), ignoreCase = true) == true

    @Suppress("DEPRECATION")
    private suspend fun resolveOne(manager: NsdManager, service: NsdServiceInfo) {
        // Some OEM NsdManager implementations never call back for a lost service;
        // time out so one stuck resolve cannot block the whole queue.
        val resolved = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
            suspendCancellableCoroutine<NsdServiceInfo?> { continuation ->
                val listener = object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        if (continuation.isActive) continuation.resume(null)
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        if (continuation.isActive) continuation.resume(serviceInfo)
                    }
                }
                try {
                    manager.resolveService(service, listener)
                } catch (t: Throwable) {
                    if (continuation.isActive) continuation.resume(null)
                }
            }
        } ?: return

        if (!isRideLinkServiceType(resolved.serviceType)) return
        val resolvedId = resolved.attributes["id"]?.toString(Charsets.UTF_8) ?: return
        if (resolvedId == nodeId) return
        val host = resolved.host?.hostAddress ?: return
        val port = resolved.port
        if (port !in 1..65535) return
        val name = resolved.attributes["name"]?.toString(Charsets.UTF_8)
            ?.takeIf { it.isNotBlank() }
            ?: resolved.serviceName
        val relay = resolved.attributes["relay"]?.toString(Charsets.UTF_8) == "1"
        try {
            onPeerResolved(NsdPeer(resolvedId, name, host, port, relay))
        } catch (_: CancellationException) {
            throw CancellationException()
        } catch (_: Throwable) {
            // Callback failures must not kill the resolver loop.
        }
    }

    private companion object {
        const val RESOLVE_TIMEOUT_MS = 4_000L
    }
}
