package griddemand

import java.time.Duration
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TokensTest {
    private val tokens = Tokens("test-secret-test-secret-test-secret")
    private val viewer = Principal("ana", Role.VIEWER, setOf("AEP"))

    @Test fun `a token round-trips its subject, role and regions`() {
        assertEquals(viewer, tokens.verify(tokens.issue(viewer, Duration.ofMinutes(5))))
        val all = Principal("ops", Role.OPERATOR, null)
        assertEquals(all, tokens.verify(tokens.issue(all, Duration.ofMinutes(5))))
    }

    @Test fun `an expired token is refused`() = assertNull(tokens.verify(tokens.issue(viewer, Duration.ofMinutes(-5))))

    @Test fun `a token signed with another key is refused`() =
        assertNull(tokens.verify(Tokens("other-secret-other-secret-other-secret").issue(viewer, Duration.ofMinutes(5))))

    @Test fun `raising the role inside a signed token is refused`() {
        val (header, body, signature) = tokens.issue(viewer, Duration.ofMinutes(5)).split('.')
        val forged = String(Base64.getUrlDecoder().decode(body)).replace("VIEWER", "OPERATOR")
        assertNull(tokens.verify("$header.${encode(forged)}.$signature"))
    }

    @Test fun `an unsigned token is refused`() {
        val body = tokens.issue(viewer, Duration.ofMinutes(5)).split('.')[1]
        assertNull(tokens.verify("${encode("""{"alg":"none"}""")}.$body."))
    }

    @Test fun `garbage is refused`() { assertNull(tokens.verify("")); assertNull(tokens.verify("a.b.c")) }

    @Test fun `a short secret is refused at startup`() {
        assertThrows(IllegalArgumentException::class.java) { Tokens("short") }
    }

    @Test fun `region scope limits access`() {
        assertTrue(viewer.canAccess("AEP")); assertFalse(viewer.canAccess("PJME"))
        assertTrue(Principal("ops", Role.OPERATOR, null).canAccess("PJME"))
    }

    private fun encode(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
}
