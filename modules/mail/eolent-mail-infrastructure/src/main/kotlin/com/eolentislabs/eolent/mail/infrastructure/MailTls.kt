package com.eolentislabs.eolent.mail.infrastructure

import java.io.FileInputStream
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertPathBuilder
import java.security.cert.CertificateFactory
import java.security.cert.PKIXBuilderParameters
import java.security.cert.PKIXRevocationChecker
import java.security.cert.X509CertSelector
import java.security.cert.X509Certificate
import javax.net.ssl.CertPathTrustManagerParameters
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * The trust of the relay's certificate: the Java runtime's authorities plus, when the operator names a file, the
 * authorities of a private network (PEM, one or more certificates), and a check for revocation that gives way only when no
 * revocation information can be had (a private authority that publishes none): a certificate that an authority revoked is
 * refused, and the chain, the validity and the host name are always checked.
 */
public object MailTls {
    public fun socketFactory(
        trustedAuthorities: Path?,
        checkRevocation: Boolean,
    ): SSLSocketFactory {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        val defaults = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        var index = 0
        for (manager in defaults.trustManagers.filterIsInstance<X509TrustManager>()) {
            for (certificate in manager.acceptedIssuers) store.setCertificateEntry("default-${index++}", certificate)
        }
        if (trustedAuthorities != null) {
            FileInputStream(trustedAuthorities.toFile()).use { input ->
                for (certificate in CertificateFactory.getInstance("X.509").generateCertificates(input)) {
                    store.setCertificateEntry("authority-${index++}", certificate as X509Certificate)
                }
            }
        }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        if (checkRevocation) {
            val builder = CertPathBuilder.getInstance("PKIX")
            val checker = builder.revocationChecker as PKIXRevocationChecker
            checker.options = setOf(PKIXRevocationChecker.Option.SOFT_FAIL)
            val parameters = PKIXBuilderParameters(store, X509CertSelector())
            parameters.addCertPathChecker(checker)
            parameters.isRevocationEnabled = false
            factory.init(CertPathTrustManagerParameters(parameters))
        } else {
            factory.init(store)
        }
        return SSLContext.getInstance("TLS").apply { init(null, factory.trustManagers, null) }.socketFactory
    }
}
