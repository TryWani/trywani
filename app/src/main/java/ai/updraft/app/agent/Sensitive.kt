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
        // Authenticators
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator", // Microsoft Authenticator
        "com.authy.authy",
        "com.okta.android.auth", // Okta Verify
        // Health
        "com.sec.android.app.shealth", // Samsung Health
        "org.iggymedia.periodtracker", // Flo
        "epic.mychart.android", // MyChart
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

    private val EMAIL = Regex("""[\w.+-]+@[\w-]+(\.[\w-]+)+""")

    /** A currency sign or code next to a number: "$1,234.56", "€ 12", "1.234,50 EUR", "₹500". */
    private val AMOUNT = Regex(
        """(?:[$€£¥₹₩₦₱₽₺₪฿]|R\$|\b(?:USD|EUR|GBP|INR|BRL|JPY|CNY|CHF|CAD|AUD|MXN|ARS|Rs\.?)\s?)\s?-?\d[\d.,']*\d?""" +
            """|-?\d[\d.,']*\s?(?:[€£₹₽₺₪]|\b(?:USD|EUR|GBP|INR|BRL|JPY|CNY|CHF|CAD|AUD|MXN|ARS|zł|kr)\b)""" +
            // A number with cents and no currency ("1,234.56"): in these apps it's a balance.
            """|\b\d[\d,.']*[.,]\d{2}\b""",
        RegexOption.IGNORE_CASE,
    )

    /** 4+ digits, also when split by single spaces or dashes: card and account numbers, codes. */
    private val DIGITS = Regex("""\d(?:[ -]?\d){3,}""")

    /** Hides emails, amounts and long numbers; the rest of the text (button names etc.) stays. */
    fun mask(text: String): String = text
        .replace(EMAIL, "[email]")
        .replace(AMOUNT, "[amount]")
        .replace(DIGITS, "[number]")

    /** What an editable field shows in a sensitive app: never its contents. */
    const val HIDDEN = "[hidden]"
}
