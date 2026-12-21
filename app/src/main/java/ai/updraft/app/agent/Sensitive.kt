package ai.updraft.app.agent

/**
 * Apps whose screen content is private: banking, payments and wallets, password managers,
 * authenticators, health. In these the agent still sees the structure (roles, positions, button
 * labels) and can navigate, but values are masked and screenshots are refused, so balances,
 * account numbers and one-time codes never reach the model.
 */
object Sensitive {

    /** Well-known package ids. A word heuristic ([WORDS]) catches the long tail. */
    val PACKAGES = setOf(
        // Payments and wallets
        "com.paypal.android.p2pmobile", // PayPal
        "com.google.android.apps.walletnfcrel", // Google Wallet
        "com.google.android.apps.nbu.paisa.user", // Google Pay (India)
        "com.venmo",
        "com.squareup.cash", // Cash App
        "com.phonepe.app",
        "net.one97.paytm",
        "com.mercadopago.wallet",
        "com.eg.android.AlipayGphone", // Alipay
        // Banks
        "com.revolut.revolut",
        "com.transferwise.android", // Wise
        "com.chase.sig.android",
        "com.infonow.bofa", // Bank of America
        "com.wf.wellsfargomobile",
        "uk.co.hsbc.hsbcukmobilebanking", // HSBC UK
        "com.htsu.hsbcpersonalbanking", // HSBC (other regions)
        "com.barclays.android.barclaysmobilebanking",
        "co.uk.getmondo", // Monzo
        "de.number26.android", // N26
        "com.nu.production", // Nubank
        // Password managers
        "com.x8bit.bitwarden",
        "com.onepassword.android", // 1Password 8
        "com.agilebits.onepassword", // 1Password 7
        "com.lastpass.lpandroid",
        "com.dashlane",
        "com.keepassdroid",
        "keepass2android.keepass2android",
        "org.keepassxc.android",
        // Authenticators
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator", // Microsoft Authenticator
        "com.authy.authy",
        "com.okta.android.auth", // Okta Verify
        "com.bitwarden.authenticator",
        // Crypto wallets
        "io.metamask",
        "com.wallet.crypto.trustapp",
        "com.coinbase.android",
        "app.phantom",
        "com.ledger.live",
        // Health
        "com.sec.android.app.shealth", // Samsung Health
        "org.iggymedia.periodtracker", // Flo
        "epic.mychart.android", // MyChart
    )

    /** Apps where non-numeric text (passwords, seed phrases, OTPs) must never reach the model. */
    val ULTRA_SENSITIVE_PACKAGES = setOf(
        "com.x8bit.bitwarden",
        "com.onepassword.android",
        "com.agilebits.onepassword",
        "com.lastpass.lpandroid",
        "com.dashlane",
        "com.keepassdroid",
        "keepass2android.keepass2android",
        "org.keepassxc.android",
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
        "com.authy.authy",
        "com.okta.android.auth",
        "com.bitwarden.authenticator",
        "io.metamask",
        "com.wallet.crypto.trustapp",
        "com.coinbase.android",
        "app.phantom",
        "com.ledger.live",
    )

    private val ULTRA_SENSITIVE_WORDS = listOf(
        "authenticator", "vault", "password", "keepass", "bitwarden",
        "1password", "lastpass", "dashlane", "metamask", "phantom", "ledger", "trustapp",
    )

    /** Anywhere in the package or app name. */
    private val WORDS = listOf("bank", "wallet", "authenticator", "vault", "password", "health")

    /**
     * "pay" only as its own word or at the start/end of one (PayPal, Paytm, GPay, Samsung Pay),
     * never in the middle of an unrelated word.
     */
    private fun hasPay(word: String) = word.startsWith("pay") || word.endsWith("pay")

    fun isSensitive(pkg: String?, label: String? = null): Boolean {
        if (pkg == null) return false
        if (pkg in PACKAGES) return true
        val text = "$pkg ${label.orEmpty()}".lowercase()
        if (WORDS.any { it in text }) return true
        return text.split(Regex("[^a-z]+")).any(::hasPay)
    }

    /** True for password managers, authenticators and crypto wallets. */
    fun isUltraSensitive(pkg: String?, label: String? = null): Boolean {
        if (pkg == null) return false
        if (pkg in ULTRA_SENSITIVE_PACKAGES) return true
        val text = "$pkg ${label.orEmpty()}".lowercase()
        return ULTRA_SENSITIVE_WORDS.any { it in text }
    }

    private val EMAIL = Regex("""[\w.+-]+@[\w-]+(\.[\w-]+)+""")

    /** A currency sign or code next to a number: "$1,234.56", "€ 12", "1.234,50 EUR", "₹500". */
    private val AMOUNT = Regex(
        """(?:[$€£¥₹₩₦₱₽₺₪฿]|R\$|\b(?:USD|EUR|GBP|INR|BRL|JPY|CNY|CHF|CAD|AUD|MXN|ARS|Rs\.?)\s?)\s?-?\d[\d.,']*\d?""" +
            """|-?\d[\d.,']*\s?(?:[€£₹₽₺₪]|\b(?:USD|EUR|GBP|INR|BRL|JPY|CNY|CHF|CAD|AUD|MXN|ARS|zł|kr)\b)""" +
            // A number with cents and no currency ("1,234.56"): in these apps it's a balance.
            """|\b\d[\d,.']*[.,]\d{2}\b""",
        RegexOption.IGNORE_CASE,
    )

    /** 3-digit CVV/CVC/CSC or 3-8 digit PIN/OTP/code values next to their keyword. */
    private val SHORT_SECRET = Regex(
        """(\b(?:cvv|cvc|csc|pin|otp|code)\b\s*[:#-]?\s*)\d{3,8}\b""",
        RegexOption.IGNORE_CASE,
    )

    /** 4+ digits, also when split by single spaces or dashes: card and account numbers, codes. */
    private val DIGITS = Regex("""\d(?:[ -]?\d){3,}""")

    /** OTP/verification context keyword check for system notification windows. */
    private val OTP_CONTEXT = Regex(
        """\b(?:otp|code|verification|verify|passcode|pin|login|sign[- ]?in|2fa)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val OTP_DIGITS = Regex("""\b\d(?:[ -]?\d){3,7}\b""")

    /** Hides emails, amounts, long numbers and 3-digit CVV/PIN values; the rest of the text stays. */
    fun mask(text: String): String = text
        .replace(EMAIL, "[email]")
        .replace(AMOUNT, "[amount]")
        .replace(DIGITS, "[number]")
        // Run after DIGITS so hyphen/space-split codes like "Code 482-913" collapse as one token.
        .replace(SHORT_SECRET, "$1[number]")

    /** Masks 4-8 digit verification codes in notifications that mention OTP/code/login context. */
    fun maskCodes(text: String): String =
        if (OTP_CONTEXT.containsMatchIn(text)) text.replace(OTP_DIGITS, "[number]") else text

    /** What an editable field or secret text shows in a sensitive app: never its contents. */
    const val HIDDEN = "[hidden]"
}
