package dev.homeshield.app.diagnostics.probes

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dev.homeshield.app.diagnostics.Probe
import dev.homeshield.app.diagnostics.ProbeResult
import dev.homeshield.app.diagnostics.ProbeStatus
import dev.homeshield.app.diagnostics.describeConnectFailure
import java.net.InetSocketAddress
import java.net.Socket

/** The address of the server inside the WireGuard tunnel (docs/ARCHITECTURE.md section 2.2). */
const val TUNNEL_SERVER_ADDRESS = "10.8.0.1"

private fun vpnActive(cm: ConnectivityManager): Boolean {
    val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
    return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
}

/** Probe 7: VPN and Private DNS state as a normal app sees it. */
class NetworkProbe : Probe {
    override val id = "network"
    override val title = "VPN and Private DNS"

    override fun run(context: Context): ProbeResult {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork
            ?: return ProbeResult(id, title, ProbeStatus.INFO, "No active network. Connect and run again.", mapOf("active_network" to "none"))
        val caps = cm.getNetworkCapabilities(network)
        val link = cm.getLinkProperties(network)

        val isVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val dnsServers = link?.dnsServers.orEmpty().mapNotNull { it.hostAddress }
        val privateDnsName = link?.privateDnsServerName

        val facts = linkedMapOf(
            "active_network" to "present",
            "transport_vpn" to isVpn.toString(),
            "capability_not_vpn" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)).toString(),
            "validated" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)).toString(),
            "interface" to (link?.interfaceName ?: "null"),
            "private_dns_active" to (link?.isPrivateDnsActive).toString(),
            "private_dns_hostname_set" to (privateDnsName != null).toString(),
            "dns_server_count" to dnsServers.size.toString(),
            "dns_is_tunnel_server" to (TUNNEL_SERVER_ADDRESS in dnsServers).toString(),
        )
        val onDevice = buildList {
            add("DNS servers: " + dnsServers.joinToString().ifEmpty { "(none)" })
            add("Private DNS hostname: " + (privateDnsName ?: "(none)"))
        }
        val summary = buildString {
            append(if (isVpn) "A VPN is active." else "No VPN is active.")
            append(" Private DNS ")
            append(if (link?.isPrivateDnsActive == true) "is active" else "is not active")
            append(if (privateDnsName != null) " with a provider hostname." else ".")
        }
        return ProbeResult(id, title, if (caps != null && link != null) ProbeStatus.WORKS else ProbeStatus.BLOCKED, summary, facts, onDevice)
    }
}

/**
 * Probe 8: can the app reach the server's tunnel address without the Local
 * Network permission? Only meaningful once the server exists (milestone M6)
 * and the WireGuard tunnel is up.
 */
class TunnelReachProbe : Probe {
    override val id = "tunnel_reach"
    override val title = "Reach the server through the tunnel"

    override fun run(context: Context): ProbeResult {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val vpn = vpnActive(cm)
        val localNetwork = context.checkSelfPermission(LOCAL_NETWORK_PERMISSION) == PackageManager.PERMISSION_GRANTED
        val facts = linkedMapOf(
            "vpn_active" to vpn.toString(),
            "local_network_permission_granted" to localNetwork.toString(),
            "target" to "$TUNNEL_SERVER_ADDRESS:$PORT",
        )

        val started = System.nanoTime()
        val failure: Exception? = try {
            Socket().use { it.connect(InetSocketAddress(TUNNEL_SERVER_ADDRESS, PORT), TIMEOUT_MS) }
            null
        } catch (e: Exception) {
            e
        }
        facts["elapsed_ms"] = ((System.nanoTime() - started) / 1_000_000).toString()
        facts["result"] = failure?.let(::describeConnectFailure) ?: "connected"

        val message = failure?.message.orEmpty()
        return when {
            failure == null ->
                ProbeResult(id, title, ProbeStatus.WORKS, "Connected. The tunnel address needs no Local Network permission.", facts)
            failure is SecurityException || "EPERM" in message || "EACCES" in message ->
                ProbeResult(id, title, ProbeStatus.BLOCKED, "Android blocked the connection. The Local Network permission is probably required.", facts)
            !vpn ->
                ProbeResult(id, title, ProbeStatus.INFO, "No VPN is active, so this could not be tested. Run again with the WireGuard tunnel up, after the server is deployed.", facts)
            else ->
                ProbeResult(id, title, ProbeStatus.ERROR, "The VPN is up but the server did not answer. Check that the server is running.", facts)
        }
    }

    private companion object {
        const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
        const val PORT = 53
        const val TIMEOUT_MS = 3000
    }
}
