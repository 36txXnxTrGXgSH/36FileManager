package com.filemanager36.app.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Détection de l'adresse du téléphone sur le réseau local.
 *
 * On n'utilise pas `WifiManager.connectionInfo.ipAddress` : il est obsolète depuis
 * Android 12, renvoie 0 sur un partage de connexion, et ne voit pas les interfaces
 * Ethernet USB ni les points d'accès mobiles.
 */
object NetworkUtil {

    /**
     * Familles d'interfaces, dans l'ordre de préférence.
     *
     * `MOBILE` et `TUNNEL` existent pour être **écartées**, pas classées en dernier.
     * Jusqu'à la 2.0.2 elles étaient simplement reléguées au rang 9 : Wi-Fi coupé et
     * données mobiles actives, cette classe renvoyait l'adresse de l'opérateur et le
     * serveur de partage s'y liait — exactement ce que la documentation de
     * `HttpShareServer.start` interdit. Beaucoup d'opérateurs attribuent une IPv4 en
     * 10.x, que `isSiteLocalAddress` accepte : le second garde-fou ne rattrapait rien.
     */
    private enum class Nic { WIFI, HOTSPOT, USB, OTHER, MOBILE, TUNNEL }

    private fun classify(name: String): Nic {
        val n = name.lowercase()
        return when {
            n.startsWith("wlan") -> Nic.WIFI
            n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap") -> Nic.HOTSPOT
            // Partage de connexion vers un ordinateur, par le câble USB.
            n.startsWith("usb") || n.startsWith("rndis") || n.startsWith("ncm") -> Nic.USB
            // rmnet / ccmni / pdp : données mobiles selon les fabricants.
            n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp") ||
                n.startsWith("ppp") || n.startsWith("clat") -> Nic.MOBILE
            n.startsWith("tun") || n.startsWith("tap") || n.startsWith("ipsec") ||
                n.startsWith("wg") -> Nic.TUNNEL
            else -> Nic.OTHER
        }
    }

    /**
     * Interface sur laquelle il est acceptable d'ouvrir un serveur ?
     *
     * Android dit à quel réseau elle appartient : les données mobiles s'appellent parfois
     * « eth0 ». Demander si le réseau *actif* est un Wi-Fi ne suffisait pas : à l'instant où le
     * Wi-Fi tombe, il l'est encore, et le partage se rouvrait sur les données mobiles. Seuls le
     * point d'accès du téléphone et son câble USB n'appartiennent à aucun réseau : là, le nom décide.
     */
    private fun isLocal(cm: ConnectivityManager, name: String): Boolean {
        val kind = classify(name)
        if (kind == Nic.MOBILE || kind == Nic.TUNNEL) return false
        @Suppress("DEPRECATION")
        val owner = cm.allNetworks.firstOrNull { cm.getLinkProperties(it)?.interfaceName == name }
            ?: return kind != Nic.OTHER
        val caps = cm.getNetworkCapabilities(owner) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    /** Interfaces du réseau local, la préférée d'abord. */
    private fun localInterfaces(context: Context): List<NetworkInterface> = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && isLocal(cm, it.name) }
            .sortedBy { classify(it.name) }
    }.getOrDefault(emptyList())

    /**
     * Adresse IPv4 sur laquelle **lier le serveur de partage**, ou null si l'appareil
     * n'est sur aucun réseau local. Les interfaces de données mobiles et de tunnel
     * (VPN, Tailscale…) sont exclues : sur les premières le téléphone serait exposé
     * depuis Internet, sur les secondes l'adresse n'est de toute façon pas joignable
     * depuis l'ordinateur du même salon.
     */
    fun shareAddress(context: Context): String? = shareAddresses(context).firstOrNull()

    /** Toutes les adresses possibles pour le partage, la préférée d'abord. */
    fun shareAddresses(context: Context): List<String> = localInterfaces(context)
        .flatMap { it.inetAddresses.toList() }
        // Privée, en plus : une adresse publique ne passe pas par la seule vertu de son interface.
        .filter { it is Inet4Address && (it.isSiteLocalAddress || it.isLinkLocalAddress) }
        .mapNotNull { it.hostAddress }

    /** Relié à un Wi-Fi, et non seulement à son propre point d'accès ou à un câble ? */
    fun onWifi(context: Context): Boolean = localInterfaces(context).any { classify(it.name) == Nic.WIFI }

    /** [other] est-il sur le même réseau que notre adresse [own] ? */
    fun isNeighbour(own: String, other: InetAddress): Boolean = runCatching {
        val mine = InetAddress.getByName(own)
        val prefix = NetworkInterface.getByInetAddress(mine).interfaceAddresses
            .first { it.address == mine }.networkPrefixLength.toInt()
        fun bits(a: InetAddress) = java.nio.ByteBuffer.wrap(a.address).int
        other is Inet4Address && prefix > 0 && (bits(mine) xor bits(other)) ushr (32 - prefix) == 0
    }.getOrDefault(false)

    /** Adresses de diffusion des réseaux locaux, pour la découverte UDP. */
    fun broadcastAddresses(context: Context): List<InetAddress> =
        // 255.255.255.255 en repli : certains routeurs ne relaient pas la diffusion
        // dirigée, mais laissent passer la diffusion limitée.
        localInterfaces(context).flatMap { nif -> nif.interfaceAddresses.mapNotNull { it.broadcast } } +
            InetAddress.getByName("255.255.255.255")

    /** Nom lisible de l'appareil, affiché à l'autre bout. */
    fun deviceName(): String {
        val manufacturer = android.os.Build.MANUFACTURER.orEmpty()
        val model = android.os.Build.MODEL.orEmpty()
        val name = if (model.startsWith(manufacturer, ignoreCase = true)) model
        else "$manufacturer $model"
        return name.trim().ifBlank { "Appareil Android" }
            .replaceFirstChar { it.uppercase() }
    }
}
