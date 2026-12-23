package griddemand

import java.time.Duration
import org.jose4j.jwa.AlgorithmConstraints
import org.jose4j.jwa.AlgorithmConstraints.ConstraintType
import org.jose4j.jws.AlgorithmIdentifiers
import org.jose4j.jws.JsonWebSignature
import org.jose4j.jwt.JwtClaims
import org.jose4j.jwt.MalformedClaimException
import org.jose4j.jwt.consumer.InvalidJwtException
import org.jose4j.jwt.consumer.JwtConsumerBuilder
import org.jose4j.keys.HmacKey

/** Roles are ordered: an operator can do everything a viewer can. */
enum class Role { VIEWER, OPERATOR }

/** [regions] limits which regions the caller can touch; null means all of them. */
data class Principal(val subject: String, val role: Role, val regions: Set<String>?) {
    fun canAccess(region: String) = regions == null || region in regions
}

/** Issues and checks HS256 bearer tokens. */
class Tokens(secret: String) {
    init {
        require(secret.toByteArray().size >= 32) { "JWT_SECRET must be at least 32 bytes" }
    }

    private val key = HmacKey(secret.toByteArray())
    private val consumer = JwtConsumerBuilder()
        .setExpectedIssuer(ISSUER)
        .setRequireExpirationTime()
        .setRequireSubject()
        .setVerificationKey(key)
        // Pin the algorithm so a token cannot pick its own, "none" included.
        .setJwsAlgorithmConstraints(AlgorithmConstraints(ConstraintType.PERMIT, AlgorithmIdentifiers.HMAC_SHA256))
        .build()

    fun issue(principal: Principal, ttl: Duration): String {
        val claims = JwtClaims().apply {
            issuer = ISSUER
            subject = principal.subject
            setExpirationTimeMinutesInTheFuture(ttl.toSeconds() / 60f)
            setIssuedAtToNow()
            setStringClaim("role", principal.role.name)
            principal.regions?.let { setStringListClaim("regions", it.toList()) }
        }
        return JsonWebSignature().also {
            it.payload = claims.toJson()
            it.key = key
            it.algorithmHeaderValue = AlgorithmIdentifiers.HMAC_SHA256
        }.compactSerialization
    }

    /** Returns null for any token that is missing, malformed, expired or not signed by us. */
    fun verify(token: String): Principal? = try {
        val claims = consumer.processToClaims(token)
        val role = Role.entries.firstOrNull { it.name == claims.getStringClaimValue("role") }
        val regions = if (claims.hasClaim("regions")) claims.getStringListClaimValue("regions").toSet() else null
        role?.let { Principal(claims.subject, it, regions) }
    } catch (_: InvalidJwtException) {
        null
    } catch (_: MalformedClaimException) {
        null
    }

    private companion object {
        const val ISSUER = "grid-demand-service"
    }
}
