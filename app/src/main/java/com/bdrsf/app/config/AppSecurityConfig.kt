// File: app/src/main/java/com/bdrsf/app/config/AppSecurityConfig.kt
package com.bdrsf.app.config

import android.net.Uri
import java.util.Locale

object AppSecurityConfig {

    // বিশ্বস্ত মূল ডোমেন এবং সাব-ডোমেন তালিকা
    private val WHITELISTED_DOMAINS: Set<String> = setOf(
        "bdrsf.com",
        "www.bdrsf.com",
        "bdremittancesupportngo.com"
    )

    // অনুমোদিত পেমেন্ট গেটওয়ে হোস্ট তালিকা
    private val ALLOWED_PAYMENT_DOMAINS: Set<String> = setOf(
        "bkash.com",
        "nagad.com.bd",
        "sslcommerz.com",
        "shurjopay.com.bd"
    )

    // অনুমোদিত এক্সটার্নাল অ্যাপ স্কিম
    private val ALLOWED_EXTERNAL_SCHEMES: Set<String> = setOf(
        "tel",
        "mailto",
        "sms",
        "whatsapp",
        "intent"
    )

    private fun parseHttpsUri(url: String?): Uri? {
        if (url.isNullOrBlank()) return null
        val uri: Uri = try {
            Uri.parse(url.trim())
        } catch (_: Exception) {
            return null
        }

        val scheme: String = uri.scheme?.lowercase(Locale.ROOT)?.trim().orEmpty()
        if (scheme != "https") return null

        val host: String = uri.host?.lowercase(Locale.ROOT)?.trim()?.trimEnd('.').orEmpty()
        if (host.isEmpty()) return null

        return uri
    }

    private fun matchesDomainOrSubdomain(host: String, allowedDomains: Set<String>): Boolean {
        val cleanHost = host.lowercase(Locale.ROOT).trim().trimEnd('.')
        return allowedDomains.any { domain ->
            val cleanDomain = domain.lowercase(Locale.ROOT).trim().trimEnd('.')
            cleanHost == cleanDomain || cleanHost.endsWith(".$cleanDomain")
        }
    }

    fun isWhitelistedUrl(url: String?): Boolean {
        val uri = parseHttpsUri(url) ?: return false
        val host = uri.host.orEmpty()
        return matchesDomainOrSubdomain(host, WHITELISTED_DOMAINS)
    }

    fun isAllowedPaymentGateway(url: String?): Boolean {
        val uri = parseHttpsUri(url) ?: return false
        val host = uri.host.orEmpty()
        return matchesDomainOrSubdomain(host, ALLOWED_PAYMENT_DOMAINS)
    }

    fun isAllowedExternalScheme(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri: Uri = try {
            Uri.parse(url.trim())
        } catch (_: Exception) {
            return false
        }

        val scheme: String = uri.scheme?.lowercase(Locale.ROOT)?.trim().orEmpty()
        return scheme.isNotEmpty() && ALLOWED_EXTERNAL_SCHEMES.contains(scheme)
    }
}
