package app.davkeep.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import app.davkeep.R
import app.davkeep.core.ClientCertificateSource
import app.davkeep.core.DavAccount
import app.davkeep.core.DavHeader

/**
 * Test connection sends at most four requests, and none that repeats one already sent: a repeat
 * says nothing new and spends a request against a service token's rate limit.
 */
class DiagnosePlanTest {

    private val full = DavAccount(
        label = "Contacts",
        baseUrl = "https://dav.example.com/",
        headers = listOf(DavHeader("CF-Access-Client-Id", "id"), DavHeader("CF-Access-Client-Secret", "secret")),
        certificate = ClientCertificateSource.KeyChainAlias("phone"),
        username = "ana",
        password = "pw",
    )

    private fun sent(plan: List<DiagnoseStep>) = plan.filterIsInstance<DiagnoseStep.Send>()

    @Test
    fun `an Account with every kind of Credentials sends all four`() {
        val plan = diagnosePlan(full)

        assertEquals(4, sent(plan).size)
        assertEquals(
            listOf(
                R.string.diagnose_variant_with_credentials,
                R.string.diagnose_variant_without_headers,
                R.string.diagnose_variant_without_certificate,
                R.string.diagnose_variant_unauthenticated,
            ),
            plan.map { it.variant },
        )
    }

    @Test
    fun `no Headers skips the request without them, and says why`() {
        val plan = diagnosePlan(full.copy(headers = emptyList()))

        assertEquals(DiagnoseStep.Skip(R.string.diagnose_variant_without_headers, R.string.diagnose_skipped_no_headers), plan[1])
        assertEquals(3, sent(plan).size)
    }

    @Test
    fun `no client certificate skips the request without one, and says why`() {
        val plan = diagnosePlan(full.copy(certificate = null))

        assertEquals(
            DiagnoseStep.Skip(R.string.diagnose_variant_without_certificate, R.string.diagnose_skipped_no_certificate),
            plan[2],
        )
        assertEquals(3, sent(plan).size)
    }

    @Test
    fun `an Account with no Credentials at all sends one request`() {
        val bare = DavAccount(label = "Open", baseUrl = "https://dav.example.com/")

        val plan = diagnosePlan(bare)

        assertEquals(4, plan.size)
        assertEquals(1, sent(plan).size)
        assertTrue(plan.drop(1).all { it is DiagnoseStep.Skip })
    }

    @Test
    fun `the requests sent are all different`() {
        listOf(full, full.copy(headers = emptyList()), full.copy(certificate = null), full.copy(password = null))
            .forEach { account ->
                val accounts = sent(diagnosePlan(account)).map { it.account }
                assertEquals(accounts.size, accounts.toSet().size)
            }
    }
}
