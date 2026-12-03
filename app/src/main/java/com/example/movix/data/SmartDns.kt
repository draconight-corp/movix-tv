package com.example.movix.data

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Résolveur DNS qui contourne les blocages des FAI.
 *
 * Les box françaises bloquent régulièrement les domaines Movix et les hébergeurs
 * d'embed (« Could not resolve host ») : l'app ne joint alors plus aucun
 * provider et affiche « aucune source » alors que le site marche via un VPN /
 * un autre DNS. On résout donc d'abord en DNS-over-HTTPS (Cloudflare, puis
 * Google), avec les IPs des résolveurs en dur pour ne pas dépendre du DNS
 * système, et on ne retombe sur le DNS système qu'en dernier recours.
 */
object SmartDns : Dns {

    private val bootstrapClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private val resolvers: List<Dns> = listOf(
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("1.1.1.1"),
                InetAddress.getByName("1.0.0.1")
            )
            .includeIPv6(false)
            .build(),
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://dns.google/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("8.8.8.8"),
                InetAddress.getByName("8.8.4.4")
            )
            .includeIPv6(false)
            .build()
    )

    override fun lookup(hostname: String): List<InetAddress> {
        for (r in resolvers) {
            try {
                val res = r.lookup(hostname)
                if (res.isNotEmpty()) return res
            } catch (_: Exception) {
                // résolveur suivant
            }
        }
        return Dns.SYSTEM.lookup(hostname)
    }
}
