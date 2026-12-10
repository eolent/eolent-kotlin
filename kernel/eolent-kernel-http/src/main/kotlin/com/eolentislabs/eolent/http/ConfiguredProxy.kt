package com.eolentislabs.eolent.http

import java.net.Proxy
import java.net.ProxySelector
import java.net.URI

/**
 * Whether an HTTP proxy is configured for a target: by the JVM (`http.proxyHost`, `https.proxyHost`, with
 * `http.nonProxyHosts`, or the application's own [ProxySelector]) or by `HTTP_PROXY`/`HTTPS_PROXY` with `NO_PROXY`. The
 * outgoing clients use none, so this only decides a warning; the proxy's address is never read out of it.
 */
internal class ConfiguredProxy(
    private val env: (String) -> String? = System::getenv,
    private val selector: () -> ProxySelector? = ProxySelector::getDefault,
) {
    fun appliesTo(target: URI): Boolean = ofJvm(target) || ofEnvironment(target)

    private fun ofJvm(target: URI): Boolean =
        runCatching { selector()?.select(target).orEmpty().any { it.type() == Proxy.Type.HTTP } }.getOrDefault(false)

    private fun ofEnvironment(target: URI): Boolean {
        val scheme = target.scheme?.lowercase() ?: return false
        val host =
            target.host
                ?.lowercase()
                ?.removePrefix("[")
                ?.removeSuffix("]") ?: return false
        if (variable("${scheme}_proxy") == null || isLoopback(host)) return false
        val port =
            if (target.port != -1) {
                target.port
            } else if (scheme == "https") {
                HTTPS
            } else {
                HTTP
            }
        return variable("no_proxy").orEmpty().split(',').none { excludes(it.trim().lowercase(), host, port) }
    }

    private fun variable(name: String): String? = (env(name) ?: env(name.uppercase()))?.takeIf { it.isNotBlank() }

    // As curl reads NO_PROXY: `*`, a host, or a domain with its subdomains, optionally with a port.
    private fun excludes(
        entry: String,
        host: String,
        port: Int,
    ): Boolean {
        if (entry == "*") return true
        val withPort = entry.count { it == ':' } == 1 || (entry.startsWith("[") && "]:" in entry)
        if (withPort && entry.substringAfterLast(':').toIntOrNull() != port) return false
        val named = (if (withPort) entry.substringBeforeLast(':') else entry).removePrefix("[").removeSuffix("]")
        val domain = named.removePrefix("*").removePrefix(".")
        return domain.isNotEmpty() && (host == domain || host.endsWith(".$domain"))
    }

    // A name that merely starts with "127." is not loopback: only an address of 127.0.0.0/8 is.
    private fun isLoopback(host: String): Boolean = host == "localhost" || host == "::1" || loopbackV4.matches(host)

    private companion object {
        const val HTTP = 80
        const val HTTPS = 443
        val loopbackV4 = Regex("""127(\.\d{1,3}){3}""")
    }
}
